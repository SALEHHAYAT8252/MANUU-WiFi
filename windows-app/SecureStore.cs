using System;
using System.Collections.Generic;
using System.IO;
using System.Security.Cryptography;
using System.Text;
using System.Web.Script.Serialization;

namespace ManuuWifiDesktop
{
    internal sealed class AppSettingsData
    {
        public string Username { get; set; }
        public string EncryptedPasswordBase64 { get; set; }
        public List<string> KnownCampusSsids { get; set; }

        public AppSettingsData()
        {
            Username = "";
            EncryptedPasswordBase64 = "";
            KnownCampusSsids = new List<string>();
        }
    }

    internal static class SecureStore
    {
        private static readonly string AppDir = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "MANUUWiFi"
        );
        private static readonly string ConfigPath = Path.Combine(AppDir, "config.json");
        private static readonly byte[] Entropy = Encoding.UTF8.GetBytes("MANUU_WIFI_DPAPI_V1");
        private static readonly JavaScriptSerializer Json = new JavaScriptSerializer();

        public const string PortalBaseUrl = "http://10.140.0.100:1000";
        public const int AutoKeepAliveMinutes = 120;

        private static string _username = "";
        private static string _password = "";
        private static HashSet<string> _knownCampusSsids =
            new HashSet<string>(StringComparer.OrdinalIgnoreCase);

        public static string Username { get { return _username; } }
        public static string Password { get { return _password; } }
        public static HashSet<string> KnownCampusSsids { get { return _knownCampusSsids; } }

        public static bool HasCredentials
        {
            get { return !string.IsNullOrWhiteSpace(_username) && !string.IsNullOrEmpty(_password); }
        }

        public static void Load()
        {
            try
            {
                if (!File.Exists(ConfigPath)) return;
                var raw = File.ReadAllText(ConfigPath, Encoding.UTF8);
                var data = Json.Deserialize<AppSettingsData>(raw);
                if (data == null) return;

                _username = (data.Username ?? "").Trim();
                if (!string.IsNullOrWhiteSpace(data.EncryptedPasswordBase64))
                {
                    var protectedBytes = Convert.FromBase64String(data.EncryptedPasswordBase64);
                    var plainBytes = ProtectedData.Unprotect(protectedBytes, Entropy, DataProtectionScope.CurrentUser);
                    _password = Encoding.UTF8.GetString(plainBytes);
                }
                if (data.KnownCampusSsids != null)
                {
                    _knownCampusSsids = new HashSet<string>(data.KnownCampusSsids, StringComparer.OrdinalIgnoreCase);
                }
            }
            catch
            {
                _username = "";
                _password = "";
            }
        }

        public static void SaveCredentials(string username, string password)
        {
            _username = (username ?? "").Trim();
            _password = password ?? "";
            Persist();
        }

        public static void AddKnownCampusSsid(string ssid)
        {
            var clean = (ssid ?? "").Trim();
            if (string.IsNullOrEmpty(clean)) return;
            if (_knownCampusSsids.Add(clean))
            {
                Persist();
            }
        }

        public static bool IsKnownOrManuuSsid(string ssid)
        {
            var clean = (ssid ?? "").Trim();
            if (string.IsNullOrEmpty(clean)) return false;
            if (clean.IndexOf("manuu", StringComparison.OrdinalIgnoreCase) >= 0) return true;
            return _knownCampusSsids.Contains(clean);
        }

        private static void Persist()
        {
            try
            {
                Directory.CreateDirectory(AppDir);
                string encryptedB64 = "";
                if (!string.IsNullOrEmpty(_password))
                {
                    var plainBytes = Encoding.UTF8.GetBytes(_password);
                    var protectedBytes = ProtectedData.Protect(plainBytes, Entropy, DataProtectionScope.CurrentUser);
                    encryptedB64 = Convert.ToBase64String(protectedBytes);
                }
                var data = new AppSettingsData
                {
                    Username = _username,
                    EncryptedPasswordBase64 = encryptedB64,
                    KnownCampusSsids = new List<string>(_knownCampusSsids)
                };
                File.WriteAllText(ConfigPath, Json.Serialize(data), Encoding.UTF8);
            }
            catch
            {
            }
        }
    }
}
