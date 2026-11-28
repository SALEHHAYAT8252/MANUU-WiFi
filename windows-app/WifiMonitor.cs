using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Text.RegularExpressions;

namespace ManuuWifiDesktop
{
    internal sealed class CurrentWifiInfo
    {
        public string Ssid { get; set; }
        public string Bssid { get; set; }
        public string Band { get; set; }
        public int SignalPercent { get; set; }

        public CurrentWifiInfo()
        {
            Ssid = "";
            Bssid = "";
            Band = "--";
        }

        public bool IsLowSignal
        {
            get { return SignalPercent > 0 && SignalPercent < 45; }
        }

        public string QualityLabel
        {
            get
            {
                if (SignalPercent >= 75) return "Strong";
                if (SignalPercent >= 45) return "Good";
                return SignalPercent > 0 ? "Low" : "Unknown";
            }
        }
    }

    internal sealed class ScannedWifiItem
    {
        public string Ssid { get; set; }
        public string Band { get; set; }
        public int SignalPercent { get; set; }
        public string Security { get; set; }

        public ScannedWifiItem()
        {
            Ssid = "";
            Band = "Wi-Fi";
            Security = "";
        }

        public bool IsOpen
        {
            get { return Security.IndexOf("Open", StringComparison.OrdinalIgnoreCase) >= 0; }
        }

        public int Score
        {
            get { return SignalPercent + (Band == "5 GHz" || Band == "6 GHz" ? 15 : 0); }
        }
    }

    internal static class WifiMonitor
    {
        public static CurrentWifiInfo GetCurrentWifi()
        {
            string output = RunNetsh("wlan show interfaces");
            if (string.IsNullOrWhiteSpace(output)) return null;

            string state = ExtractField(output, "State");
            if (!state.Equals("connected", StringComparison.OrdinalIgnoreCase)) return null;

            string ssid = ExtractField(output, "SSID");
            if (string.IsNullOrWhiteSpace(ssid)) return null;

            string bssid = ExtractField(output, "AP BSSID");
            if (string.IsNullOrWhiteSpace(bssid)) bssid = ExtractField(output, "BSSID");

            string band = ExtractField(output, "Band");
            if (string.IsNullOrWhiteSpace(band))
            {
                string channelStr = ExtractField(output, "Channel");
                int ch;
                if (int.TryParse(channelStr, out ch))
                    band = ch > 14 ? "5 GHz" : "2.4 GHz";
                else
                    band = "--";
            }
            else if (band.Contains("5")) band = "5 GHz";
            else if (band.Contains("6")) band = "6 GHz";
            else if (band.Contains("2.4")) band = "2.4 GHz";

            string sigStr = ExtractField(output, "Signal").Replace("%", "").Trim();
            int sig = 0;
            int.TryParse(sigStr, out sig);

            return new CurrentWifiInfo
            {
                Ssid = ssid,
                Bssid = bssid,
                Band = band,
                SignalPercent = sig
            };
        }

        public static List<ScannedWifiItem> ScanNetworks()
        {
            string output = RunNetsh("wlan show networks mode=bssid");
            var bySsid = new Dictionary<string, ScannedWifiItem>(StringComparer.OrdinalIgnoreCase);
            if (string.IsNullOrWhiteSpace(output)) return new List<ScannedWifiItem>();

            string currentSsid = "";
            string currentAuth = "";
            string currentBand = "Wi-Fi";
            int currentSignal = 0;

            foreach (var rawLine in output.Split(new[] { '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries))
            {
                string line = rawLine.Trim();
                var ssidMatch = Regex.Match(line, @"^SSID\s+\d+\s*:\s*(.*)$", RegexOptions.IgnoreCase);
                if (ssidMatch.Success)
                {
                    currentSsid = ssidMatch.Groups[1].Value.Trim();
                    currentAuth = "";
                    currentBand = "Wi-Fi";
                    currentSignal = 0;
                    continue;
                }

                if (string.IsNullOrEmpty(currentSsid)) continue;

                if (line.StartsWith("Authentication", StringComparison.OrdinalIgnoreCase))
                {
                    currentAuth = AfterColon(line);
                }
                else if (line.StartsWith("Signal", StringComparison.OrdinalIgnoreCase))
                {
                    int.TryParse(AfterColon(line).Replace("%", "").Trim(), out currentSignal);
                }
                else if (line.StartsWith("Band", StringComparison.OrdinalIgnoreCase))
                {
                    string b = AfterColon(line);
                    if (b.Contains("5")) currentBand = "5 GHz";
                    else if (b.Contains("6")) currentBand = "6 GHz";
                    else if (b.Contains("2.4")) currentBand = "2.4 GHz";
                }
                else if (line.StartsWith("Channel", StringComparison.OrdinalIgnoreCase))
                {
                    int ch;
                    if (int.TryParse(AfterColon(line), out ch))
                    {
                        if (currentBand == "Wi-Fi") currentBand = ch > 14 ? "5 GHz" : "2.4 GHz";
                    }
                    var item = new ScannedWifiItem
                    {
                        Ssid = currentSsid,
                        Band = currentBand,
                        SignalPercent = currentSignal,
                        Security = currentAuth
                    };
                    ScannedWifiItem existing;
                    if (!bySsid.TryGetValue(currentSsid, out existing) || item.Score > existing.Score)
                    {
                        bySsid[currentSsid] = item;
                    }
                }
            }

            return bySsid.Values.OrderByDescending(x => x.Score).ToList();
        }

        public static ScannedWifiItem FindStrongerCampusAlternative(CurrentWifiInfo current)
        {
            if (current == null || !SecureStore.IsKnownOrManuuSsid(current.Ssid)) return null;
            var list = ScanNetworks();
            return list.FirstOrDefault(x =>
                SecureStore.IsKnownOrManuuSsid(x.Ssid) &&
                x.SignalPercent >= 55 &&
                (!x.Ssid.Equals(current.Ssid, StringComparison.OrdinalIgnoreCase) ||
                 (x.Band == "5 GHz" && current.Band != "5 GHz")) &&
                x.Score >= current.SignalPercent + 15);
        }

        public static bool ConnectToSsid(string ssid)
        {
            if (string.IsNullOrWhiteSpace(ssid)) return false;
            string safe = ssid.Replace("\"", "");
            string res = RunNetsh("wlan connect name=\"" + safe + "\"");
            return res.IndexOf("successfully", StringComparison.OrdinalIgnoreCase) >= 0;
        }

        private static string ExtractField(string text, string label)
        {
            var m = Regex.Match(text, @"^\s*" + Regex.Escape(label) + @"\s*:\s*(.+)$",
                RegexOptions.IgnoreCase | RegexOptions.Multiline);
            return m.Success ? m.Groups[1].Value.Trim() : "";
        }

        private static string AfterColon(string line)
        {
            int idx = line.IndexOf(':');
            return idx >= 0 && idx + 1 < line.Length ? line.Substring(idx + 1).Trim() : "";
        }

        private static string RunNetsh(string args)
        {
            try
            {
                var psi = new ProcessStartInfo
                {
                    FileName = "netsh.exe",
                    Arguments = args,
                    UseShellExecute = false,
                    RedirectStandardOutput = true,
                    CreateNoWindow = true
                };
                using (var p = Process.Start(psi))
                {
                    if (p == null) return "";
                    string output = p.StandardOutput.ReadToEnd();
                    p.WaitForExit(3000);
                    return output;
                }
            }
            catch
            {
                return "";
            }
        }
    }
}
