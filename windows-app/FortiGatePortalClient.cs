using System;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Text;
using System.Text.RegularExpressions;

namespace ManuuWifiDesktop
{
    internal enum AuthState
    {
        Stopped,
        Connecting,
        Connected,
        Error
    }

    internal sealed class AuthResult
    {
        public AuthState State { get; set; }
        public string Message { get; set; }
        public string KeepAliveUrl { get; set; }
        public string LogoutUrl { get; set; }
        public int RemainingSeconds { get; set; }
        public bool ConfirmedCampusPortal { get; set; }

        public AuthResult()
        {
            Message = "";
        }
    }

    internal static class FortiGatePortalClient
    {
        private static readonly string[] ProbeUrls =
        {
            "http://connectivitycheck.gstatic.com/generate_204",
            "http://detectportal.firefox.com/success.txt",
            "http://www.msftconnecttest.com/connecttest.txt",
            "http://neverssl.com/"
        };

        private static readonly string[] PublicProbeHosts =
        {
            "1.1.1.1",
            "connectivitycheck.gstatic.com",
            "neverssl.com"
        };

        public static AuthResult EnsureConnectedAndKeepAlive(
            string username,
            string password,
            string savedKeepAliveUrl)
        {
            if (string.IsNullOrWhiteSpace(username) || string.IsNullOrEmpty(password))
            {
                return new AuthResult { State = AuthState.Error, Message = "Enter username and password first." };
            }

            try
            {
                if (!string.IsNullOrWhiteSpace(savedKeepAliveUrl))
                {
                    var keepRes = RefreshKeepAlive(savedKeepAliveUrl);
                    if (keepRes.IsAlive)
                    {
                        string captiveLogin;
                        bool online;
                        DetectCaptiveOrOnline(out captiveLogin, out online);
                        if (!string.IsNullOrEmpty(captiveLogin))
                        {
                            return PerformLoginAtUrl(captiveLogin, username, password);
                        }
                        return new AuthResult
                        {
                            State = AuthState.Connected,
                            Message = "Connected",
                            KeepAliveUrl = keepRes.KeepAliveUrl ?? savedKeepAliveUrl,
                            LogoutUrl = keepRes.LogoutUrl,
                            RemainingSeconds = keepRes.RemainingSeconds > 0 ? keepRes.RemainingSeconds : 10800,
                            ConfirmedCampusPortal = true
                        };
                    }
                    if (!string.IsNullOrEmpty(keepRes.RedirectLoginUrl))
                    {
                        return PerformLoginAtUrl(keepRes.RedirectLoginUrl, username, password);
                    }
                }

                string loginUrl;
                bool isOnline;
                DetectCaptiveOrOnline(out loginUrl, out isOnline);

                if (!string.IsNullOrEmpty(loginUrl))
                {
                    return PerformLoginAtUrl(loginUrl, username, password);
                }

                if (isOnline)
                {
                    return new AuthResult
                    {
                        State = AuthState.Connected,
                        Message = "Connected",
                        KeepAliveUrl = savedKeepAliveUrl,
                        RemainingSeconds = 10800,
                        ConfirmedCampusPortal = false
                    };
                }

                string directLogin = InspectUrlForLogin(SecureStore.PortalBaseUrl);
                if (!string.IsNullOrEmpty(directLogin))
                {
                    return PerformLoginAtUrl(directLogin, username, password);
                }

                return new AuthResult
                {
                    State = AuthState.Error,
                    Message = "Campus Wi-Fi portal not reachable."
                };
            }
            catch (Exception ex)
            {
                return new AuthResult { State = AuthState.Error, Message = ex.Message };
            }
        }

        public static bool Logout(string logoutUrl, string keepAliveUrl)
        {
            string target = !string.IsNullOrWhiteSpace(logoutUrl)
                ? logoutUrl
                : (!string.IsNullOrWhiteSpace(keepAliveUrl)
                    ? keepAliveUrl.Replace("/keepalive?", "/logout?")
                    : null);
            if (string.IsNullOrWhiteSpace(target)) return false;

            try
            {
                var resp = SendGet(target);
                return resp.StatusCode >= 200 && resp.StatusCode < 400;
            }
            catch
            {
                return false;
            }
        }

        private sealed class HttpResult
        {
            public int StatusCode;
            public string Location;
            public string Body;

            public HttpResult()
            {
                Body = "";
            }
        }

        private sealed class KeepAliveCheck
        {
            public bool IsAlive;
            public string KeepAliveUrl;
            public string LogoutUrl;
            public string RedirectLoginUrl;
            public int RemainingSeconds;
        }

        private static KeepAliveCheck RefreshKeepAlive(string keepAliveUrl)
        {
            var res = new KeepAliveCheck();
            try
            {
                var http = SendGet(keepAliveUrl);
                if (!string.IsNullOrEmpty(http.Location) &&
                    http.Location.IndexOf("fgtauth", StringComparison.OrdinalIgnoreCase) >= 0)
                {
                    res.RedirectLoginUrl = ResolveUrl(keepAliveUrl, http.Location);
                    return res;
                }

                string htmlRedirect = ExtractRedirectFromHtml(http.Body, keepAliveUrl);
                if (!string.IsNullOrEmpty(htmlRedirect) &&
                    htmlRedirect.IndexOf("fgtauth", StringComparison.OrdinalIgnoreCase) >= 0)
                {
                    res.RedirectLoginUrl = htmlRedirect;
                    return res;
                }

                if (http.StatusCode >= 200 && http.StatusCode < 300 &&
                    (ContainsIgnoreCase(http.Body, "keepalive") ||
                     ContainsIgnoreCase(http.Body, "Time Remaining") ||
                     ContainsIgnoreCase(http.Body, "logout")))
                {
                    res.IsAlive = true;
                    res.KeepAliveUrl = ExtractKeepAliveUrl(http.Body, keepAliveUrl) ?? keepAliveUrl;
                    res.LogoutUrl = ExtractLogoutUrl(http.Body, res.KeepAliveUrl);
                    res.RemainingSeconds = ParseRemainingSeconds(http.Body);
                }
            }
            catch
            {
            }
            return res;
        }

        private static void DetectCaptiveOrOnline(out string loginUrl, out bool isOnline)
        {
            loginUrl = null;
            isOnline = false;

            foreach (var probe in ProbeUrls)
            {
                string current = probe;
                for (int hop = 0; hop < 4; hop++)
                {
                    HttpResult http;
                    try
                    {
                        http = SendGet(current);
                    }
                    catch
                    {
                        break;
                    }

                    if (http.StatusCode == 204)
                    {
                        isOnline = true;
                        return;
                    }
                    if (http.StatusCode >= 200 && http.StatusCode < 300 &&
                        ((ContainsIgnoreCase(current, "detectportal.firefox.com") &&
                          string.Equals((http.Body ?? "").Trim(), "success", StringComparison.OrdinalIgnoreCase)) ||
                         (ContainsIgnoreCase(current, "msftconnecttest.com") &&
                          ContainsIgnoreCase(http.Body, "Microsoft Connect Test"))))
                    {
                        isOnline = true;
                        return;
                    }

                    if (ContainsIgnoreCase(current, "fgtauth") ||
                        (ContainsIgnoreCase(http.Body, "fgtauth") && ContainsIgnoreCase(http.Body, "<form")))
                    {
                        loginUrl = current;
                        return;
                    }

                    string nextUrl = null;
                    if (!string.IsNullOrEmpty(http.Location))
                    {
                        string resolved = ResolveUrl(current, http.Location);
                        if (ContainsIgnoreCase(resolved, "fgtauth") || ContainsIgnoreCase(resolved, "login?"))
                        {
                            loginUrl = resolved;
                            return;
                        }
                        Uri uri;
                        if (resolved.StartsWith("https://", StringComparison.OrdinalIgnoreCase) &&
                            Uri.TryCreate(resolved, UriKind.Absolute, out uri) &&
                            !IsCampusOrPrivateHost(uri.Host) &&
                            IsKnownPublicProbeHost(uri.Host))
                        {
                            isOnline = true;
                            return;
                        }
                        nextUrl = resolved;
                    }
                    else
                    {
                        string htmlRedirect = ExtractRedirectFromHtml(http.Body, current);
                        if (!string.IsNullOrEmpty(htmlRedirect))
                        {
                            if (ContainsIgnoreCase(htmlRedirect, "fgtauth"))
                            {
                                loginUrl = htmlRedirect;
                                return;
                            }
                            nextUrl = htmlRedirect;
                        }
                        else if (ContainsIgnoreCase(http.Body, "<form") &&
                                 ContainsIgnoreCase(http.Body, "password"))
                        {
                            Uri uri;
                            if (Uri.TryCreate(current, UriKind.Absolute, out uri) &&
                                IsCampusOrPrivateHost(uri.Host))
                            {
                                loginUrl = current;
                                return;
                            }
                        }
                    }

                    if (string.IsNullOrEmpty(nextUrl) || nextUrl == current) break;
                    current = nextUrl;
                }
            }
        }

        private static string InspectUrlForLogin(string url)
        {
            try
            {
                var http = SendGet(url);
                if (!string.IsNullOrEmpty(http.Location))
                {
                    string resolved = ResolveUrl(url, http.Location);
                    if (ContainsIgnoreCase(resolved, "fgtauth") || ContainsIgnoreCase(resolved, "login?"))
                        return resolved;
                }
                string htmlRedir = ExtractRedirectFromHtml(http.Body, url);
                if (!string.IsNullOrEmpty(htmlRedir) && ContainsIgnoreCase(htmlRedir, "fgtauth"))
                    return htmlRedir;
                if (ContainsIgnoreCase(http.Body, "<form") && ContainsIgnoreCase(http.Body, "password"))
                    return url;
            }
            catch
            {
            }
            return null;
        }

        private static AuthResult PerformLoginAtUrl(string loginUrl, string username, string password)
        {
            try
            {
                var page = SendGet(loginUrl);
                if (!string.IsNullOrEmpty(page.Location) && ContainsIgnoreCase(page.Location, "keepalive"))
                {
                    string keep = ResolveUrl(loginUrl, page.Location);
                    return new AuthResult
                    {
                        State = AuthState.Connected,
                        Message = "Connected",
                        KeepAliveUrl = keep,
                        LogoutUrl = keep.Replace("/keepalive?", "/logout?"),
                        RemainingSeconds = 10800,
                        ConfirmedCampusPortal = true
                    };
                }

                if (string.IsNullOrWhiteSpace(page.Body))
                {
                    return new AuthResult { State = AuthState.Error, Message = "Empty response from portal." };
                }

                string actionUrl;
                var fields = ParseLoginForm(loginUrl, page.Body, username, password, out actionUrl);
                if (fields == null)
                {
                    return new AuthResult { State = AuthState.Error, Message = "Login form not found on portal." };
                }

                var post = SendPostForm(actionUrl, loginUrl, fields);
                if (!string.IsNullOrEmpty(post.Location))
                {
                    string resolved = ResolveUrl(actionUrl, post.Location);
                    if (ContainsIgnoreCase(resolved, "keepalive"))
                    {
                        return new AuthResult
                        {
                            State = AuthState.Connected,
                            Message = "Connected",
                            KeepAliveUrl = resolved,
                            LogoutUrl = resolved.Replace("/keepalive?", "/logout?"),
                            RemainingSeconds = 10800,
                            ConfirmedCampusPortal = true
                        };
                    }
                    if (ContainsIgnoreCase(resolved, "fgtauth"))
                    {
                        return new AuthResult { State = AuthState.Error, Message = "Invalid username or password." };
                    }
                }

                if (IsAuthFailure(post.Body))
                {
                    return new AuthResult { State = AuthState.Error, Message = "Invalid username or password." };
                }

                string keepAliveUrl = ExtractKeepAliveUrl(post.Body, actionUrl);
                if (string.IsNullOrEmpty(keepAliveUrl))
                {
                    string redir = ExtractRedirectFromHtml(post.Body, actionUrl);
                    if (!string.IsNullOrEmpty(redir) && ContainsIgnoreCase(redir, "keepalive"))
                        keepAliveUrl = redir;
                }

                if (!string.IsNullOrEmpty(keepAliveUrl))
                {
                    int rem = ParseRemainingSeconds(post.Body);
                    return new AuthResult
                    {
                        State = AuthState.Connected,
                        Message = "Connected",
                        KeepAliveUrl = keepAliveUrl,
                        LogoutUrl = ExtractLogoutUrl(post.Body, keepAliveUrl),
                        RemainingSeconds = rem > 0 ? rem : 10800,
                        ConfirmedCampusPortal = true
                    };
                }

                if (IsFastInternetReachable())
                {
                    return new AuthResult
                    {
                        State = AuthState.Connected,
                        Message = "Connected",
                        RemainingSeconds = 10800,
                        ConfirmedCampusPortal = true
                    };
                }

                return new AuthResult { State = AuthState.Error, Message = "Portal did not confirm login. Retry." };
            }
            catch (Exception ex)
            {
                return new AuthResult { State = AuthState.Error, Message = ex.Message };
            }
        }

        private static bool IsFastInternetReachable()
        {
            try
            {
                var r = SendGet("http://connectivitycheck.gstatic.com/generate_204");
                return r.StatusCode == 204;
            }
            catch
            {
                return false;
            }
        }

        private static Dictionary<string, string> ParseLoginForm(
            string pageUrl,
            string html,
            string username,
            string password,
            out string actionUrl)
        {
            actionUrl = ResolveUrl(pageUrl, "/");
            var formMatch = Regex.Match(
                html,
                @"<form\b([^>]*)>(.*?)</form>",
                RegexOptions.IgnoreCase | RegexOptions.Singleline
            );
            if (!formMatch.Success) return null;

            string formAttrs = formMatch.Groups[1].Value;
            string formInner = formMatch.Groups[2].Value;
            string rawAction = GetAttr(formAttrs, "action");
            actionUrl = ResolveUrl(pageUrl, string.IsNullOrWhiteSpace(rawAction) ? "/" : rawAction);

            var fields = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            bool userSet = false;
            bool passSet = false;

            var inputMatches = Regex.Matches(formInner, @"<input\b([^>]*)/?>", RegexOptions.IgnoreCase | RegexOptions.Singleline);
            foreach (Match m in inputMatches)
            {
                string attrs = m.Groups[1].Value;
                string name = GetAttr(attrs, "name").Trim();
                if (string.IsNullOrEmpty(name)) continue;

                string type = GetAttr(attrs, "type").Trim().ToLowerInvariant();
                string value = WebUtility.HtmlDecode(GetAttr(attrs, "value"));
                string lowerName = name.ToLowerInvariant();

                if (type == "submit" || type == "button" || type == "reset" || type == "image")
                    continue;

                if (type == "password" || lowerName.Contains("pass"))
                {
                    fields[name] = password;
                    passSet = true;
                }
                else if ((type == "text" || type == "email" || type == "") &&
                         (lowerName.Contains("user") || lowerName.Contains("login") || lowerName == "uname"))
                {
                    fields[name] = username;
                    userSet = true;
                }
                else if (type == "hidden")
                {
                    fields[name] = value;
                }
                else if (!userSet && (type == "text" || type == ""))
                {
                    fields[name] = username;
                    userSet = true;
                }
                else
                {
                    fields[name] = value;
                }
            }

            if (!userSet) fields["username"] = username;
            if (!passSet) fields["password"] = password;

            string magic = ExtractMagicFromUrl(pageUrl);
            if (!string.IsNullOrEmpty(magic) && (!fields.ContainsKey("magic") || string.IsNullOrEmpty(fields["magic"])))
            {
                fields["magic"] = magic;
            }
            if (!fields.ContainsKey("4Tredir"))
            {
                fields["4Tredir"] = "http://connectivitycheck.gstatic.com/generate_204";
            }

            return fields;
        }

        private static string GetAttr(string attrs, string attrName)
        {
            var m = Regex.Match(
                attrs,
                @"\b" + Regex.Escape(attrName) + @"\s*=\s*(?:""([^""]*)""|'([^']*)'|([^\s>]+))",
                RegexOptions.IgnoreCase
            );
            if (!m.Success) return "";
            if (m.Groups[1].Success) return m.Groups[1].Value;
            if (m.Groups[2].Success) return m.Groups[2].Value;
            return m.Groups[3].Value;
        }

        private static HttpResult SendGet(string url)
        {
            var req = (HttpWebRequest)WebRequest.Create(url);
            req.Method = "GET";
            req.Timeout = 3500;
            req.ReadWriteTimeout = 4000;
            req.AllowAutoRedirect = false;
            req.Headers["Cache-Control"] = "no-cache";
            return ReadResponse(req);
        }

        private static HttpResult SendPostForm(string url, string referer, Dictionary<string, string> fields)
        {
            var sb = new StringBuilder();
            bool first = true;
            foreach (var kv in fields)
            {
                if (!first) sb.Append('&');
                first = false;
                sb.Append(Uri.EscapeDataString(kv.Key));
                sb.Append('=');
                sb.Append(Uri.EscapeDataString(kv.Value ?? ""));
            }

            byte[] payload = Encoding.UTF8.GetBytes(sb.ToString());
            var req = (HttpWebRequest)WebRequest.Create(url);
            req.Method = "POST";
            req.Timeout = 4000;
            req.ReadWriteTimeout = 4500;
            req.AllowAutoRedirect = false;
            req.ContentType = "application/x-www-form-urlencoded";
            req.Referer = referer;
            req.ContentLength = payload.Length;
            using (var stream = req.GetRequestStream())
            {
                stream.Write(payload, 0, payload.Length);
            }
            return ReadResponse(req);
        }

        private static HttpResult ReadResponse(HttpWebRequest req)
        {
            HttpWebResponse resp = null;
            try
            {
                resp = (HttpWebResponse)req.GetResponse();
            }
            catch (WebException ex)
            {
                resp = ex.Response as HttpWebResponse;
                if (resp == null) throw;
            }

            using (resp)
            {
                var result = new HttpResult
                {
                    StatusCode = (int)resp.StatusCode,
                    Location = resp.Headers["Location"]
                };
                using (var stream = resp.GetResponseStream())
                {
                    if (stream != null)
                    {
                        using (var reader = new StreamReader(stream, Encoding.UTF8))
                        {
                            result.Body = reader.ReadToEnd();
                        }
                    }
                }
                return result;
            }
        }

        private static string ExtractRedirectFromHtml(string html, string baseUrl)
        {
            if (string.IsNullOrWhiteSpace(html)) return null;

            var meta = Regex.Match(html, @"<meta[^>]*http-equiv\s*=\s*[""']?refresh[""']?[^>]*content\s*=\s*[""'][^""']*url\s*=\s*([^""'>\s]+)", RegexOptions.IgnoreCase);
            if (meta.Success) return ResolveUrl(baseUrl, meta.Groups[1].Value);

            string[] jsPatterns =
            {
                @"window\.location(?:\.href)?\s*=\s*['""]([^'""]+)['""]",
                @"location\.replace\(\s*['""]([^'""]+)['""]\s*\)",
                @"location\.href\s*=\s*['""]([^'""]+)['""]"
            };
            foreach (var p in jsPatterns)
            {
                var m = Regex.Match(html, p, RegexOptions.IgnoreCase);
                if (m.Success) return ResolveUrl(baseUrl, m.Groups[1].Value);
            }

            var fgt = Regex.Match(html, @"(https?://[^\s""'<>]+/fgtauth\?[0-9a-fA-F]+|/fgtauth\?[0-9a-fA-F]+)");
            return fgt.Success ? ResolveUrl(baseUrl, fgt.Groups[1].Value) : null;
        }

        private static string ExtractKeepAliveUrl(string html, string baseUrl)
        {
            var m = Regex.Match(html ?? "", @"(https?://[^\s""'<>]+/keepalive\?[0-9a-fA-F]+|/keepalive\?[0-9a-fA-F]+)");
            return m.Success ? ResolveUrl(baseUrl, m.Groups[1].Value) : null;
        }

        private static string ExtractLogoutUrl(string html, string baseUrl)
        {
            var m = Regex.Match(html ?? "", @"(https?://[^\s""'<>]+/logout\?[0-9a-fA-F]+|/logout\?[0-9a-fA-F]+)");
            return m.Success ? ResolveUrl(baseUrl, m.Groups[1].Value) : null;
        }

        private static string ExtractMagicFromUrl(string url)
        {
            if (string.IsNullOrEmpty(url)) return null;
            var m = Regex.Match(url, @"\?([0-9a-fA-F]{6,})");
            return m.Success ? m.Groups[1].Value : null;
        }

        private static int ParseRemainingSeconds(string html)
        {
            var m = Regex.Match(html ?? "", @"\b(\d{1,2}):(\d{2}):(\d{2})\b");
            if (!m.Success) return 0;
            int h, min, s;
            if (int.TryParse(m.Groups[1].Value, out h) &&
                int.TryParse(m.Groups[2].Value, out min) &&
                int.TryParse(m.Groups[3].Value, out s))
            {
                return h * 3600 + min * 60 + s;
            }
            return 0;
        }

        private static bool IsAuthFailure(string html)
        {
            string lower = (html ?? "").ToLowerInvariant();
            return (lower.Contains("authentication failed") ||
                    lower.Contains("invalid username") ||
                    lower.Contains("invalid password") ||
                    lower.Contains("permission denied") ||
                    lower.Contains("account locked")) && !lower.Contains("keepalive");
        }

        private static string ResolveUrl(string baseUrl, string rel)
        {
            var trimmed = (rel ?? "").Trim();
            if (trimmed.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ||
                trimmed.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
            {
                return trimmed;
            }
            Uri baseUri, resolved;
            if (Uri.TryCreate(baseUrl, UriKind.Absolute, out baseUri) &&
                Uri.TryCreate(baseUri, trimmed, out resolved))
            {
                return resolved.AbsoluteUri;
            }
            return trimmed;
        }

        private static bool IsCampusOrPrivateHost(string host)
        {
            if (string.IsNullOrEmpty(host)) return false;
            return host.StartsWith("10.") ||
                   host.StartsWith("192.168.") ||
                   Regex.IsMatch(host, @"^172\.(1[6-9]|2\d|3[0-1])\.") ||
                   ContainsIgnoreCase(host, "manuu");
        }

        private static bool IsKnownPublicProbeHost(string host)
        {
            foreach (var h in PublicProbeHosts)
            {
                if (string.Equals(h, host, StringComparison.OrdinalIgnoreCase)) return true;
            }
            return false;
        }

        private static bool ContainsIgnoreCase(string text, string value)
        {
            return text != null && text.IndexOf(value, StringComparison.OrdinalIgnoreCase) >= 0;
        }
    }
}
