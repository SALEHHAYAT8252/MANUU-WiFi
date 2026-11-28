using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Net.NetworkInformation;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace ManuuWifiDesktop
{
    internal sealed class MainForm : Form
    {
        private readonly Color BrandNavy = Color.FromArgb(11, 31, 58);
        private readonly Color BrandNavyLight = Color.FromArgb(20, 52, 94);
        private readonly Color BrandCyan = Color.FromArgb(14, 165, 233);
        private readonly Color BrandCyanDark = Color.FromArgb(2, 132, 199);
        private readonly Color BrandGreen = Color.FromArgb(16, 185, 129);
        private readonly Color BrandGreenDark = Color.FromArgb(5, 150, 105);
        private readonly Color BrandRed = Color.FromArgb(220, 38, 38);
        private readonly Color BrandAmber = Color.FromArgb(180, 83, 9);
        private readonly Color SurfaceBg = Color.FromArgb(238, 243, 249);
        private readonly Color CardStroke = Color.FromArgb(220, 229, 240);
        private readonly Color TextPrimary = Color.FromArgb(15, 23, 42);
        private readonly Color TextSecondary = Color.FromArgb(71, 85, 105);

        private Panel _headerPanel;
        private Label _lblStateBadge;
        private Label _lblCountdown;
        private Label _lblErrorDetail;
        private Button _btnLogin;
        private Button _btnStop;
        private Label _lblWifiSignal;
        private Button _btnSelectWifi;
        private BufferedCirclePanel _circlePanel;
        private Label _lblCircleStatus;
        private TextBox _txtUsername;
        private TextBox _txtPassword;
        private Button _btnTogglePass;
        private Button _btnSaveCredential;

        private NotifyIcon _trayIcon;
        private bool _forceExit;

        private readonly System.Windows.Forms.Timer _uiTimer;
        private readonly System.Windows.Forms.Timer _keepAliveTimer;
        private readonly System.Windows.Forms.Timer _roamTimer;
        private readonly SemaphoreSlim _authLock = new SemaphoreSlim(1, 1);

        private AuthState _state = AuthState.Stopped;
        private bool _serviceEnabled;
        private string _statusDetail = "";
        private string _keepAliveUrl;
        private string _logoutUrl;
        private DateTime _expiresAtUtc = DateTime.MinValue;
        private string _lastBssid = "";
        private int _spinnerAngle;
        private bool _credentialsRejected;

        public MainForm()
        {
            Text = "MANUU WIFI LOGIN";
            ClientSize = new Size(440, 690);
            FormBorderStyle = FormBorderStyle.FixedSingle;
            MaximizeBox = false;
            StartPosition = FormStartPosition.CenterScreen;
            BackColor = SurfaceBg;
            Font = new Font("Segoe UI", 9.5f);
            Icon = CreateAppIcon();

            BuildUi();
            SetupTray();

            SecureStore.Load();
            _txtUsername.Text = SecureStore.Username;
            _txtPassword.Text = SecureStore.Password;

            _uiTimer = new System.Windows.Forms.Timer { Interval = 45 };
            _uiTimer.Tick += OnUiTick;
            _uiTimer.Start();

            _keepAliveTimer = new System.Windows.Forms.Timer { Interval = SecureStore.AutoKeepAliveMinutes * 60 * 1000 };
            _keepAliveTimer.Tick += async (s, e) =>
            {
                if (_serviceEnabled && !_credentialsRejected)
                    await RunPortalCheckAsync();
            };

            _roamTimer = new System.Windows.Forms.Timer { Interval = 10000 };
            _roamTimer.Tick += OnRoamCheckTick;
            _roamTimer.Start();

            NetworkChange.NetworkAddressChanged += OnNetworkAddressChanged;

            UpdateUiState();
            RefreshWifiSignalSummary();
        }

        private void BuildUi()
        {
            // Header
            _headerPanel = new Panel
            {
                Dock = DockStyle.Top,
                Height = 72,
                Padding = new Padding(18, 12, 18, 12)
            };
            _headerPanel.Paint += (s, e) =>
            {
                e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
                using (var br = new LinearGradientBrush(_headerPanel.ClientRectangle, BrandNavy, BrandNavyLight, 135f))
                {
                    e.Graphics.FillRectangle(br, _headerPanel.ClientRectangle);
                }
                DrawLogo(e.Graphics, new Rectangle(18, 14, 42, 42));
            };

            var lblTitle = new Label
            {
                Text = "MANUU WIFI LOGIN",
                ForeColor = Color.White,
                BackColor = Color.Transparent,
                Font = new Font("Segoe UI", 13.5f, FontStyle.Bold),
                Location = new Point(70, 21),
                AutoSize = true
            };

            var btnWebsite = new Button
            {
                Text = "Website",
                Size = new Size(76, 32),
                Location = new Point(264, 20),
                FlatStyle = FlatStyle.Flat,
                ForeColor = Color.White,
                BackColor = BrandNavyLight,
                Font = new Font("Segoe UI", 8.5f, FontStyle.Bold),
                Cursor = Cursors.Hand
            };
            btnWebsite.FlatAppearance.BorderColor = Color.FromArgb(100, 116, 139);
            btnWebsite.FlatAppearance.BorderSize = 1;
            btnWebsite.Click += (s, e) => OpenWebsite();

            var btnHelp = new Button
            {
                Text = "Help",
                Size = new Size(72, 32),
                Location = new Point(348, 20),
                FlatStyle = FlatStyle.Flat,
                ForeColor = Color.White,
                BackColor = BrandNavyLight,
                Font = new Font("Segoe UI", 9f, FontStyle.Bold),
                Cursor = Cursors.Hand
            };
            btnHelp.FlatAppearance.BorderColor = Color.FromArgb(100, 116, 139);
            btnHelp.FlatAppearance.BorderSize = 1;
            btnHelp.Click += (s, e) => ShowHelpDialog();

            _headerPanel.Controls.Add(lblTitle);
            _headerPanel.Controls.Add(btnWebsite);
            _headerPanel.Controls.Add(btnHelp);
            Controls.Add(_headerPanel);

            // Card 1: Status + Login/Stop + Wi-Fi Selector
            var card1 = CreateCardPanel(new Point(18, 90), new Size(404, 178));
            _lblStateBadge = new Label
            {
                Text = "STOPPED",
                Location = new Point(16, 14),
                AutoSize = true,
                Padding = new Padding(8, 3, 8, 3),
                Font = new Font("Segoe UI", 8f, FontStyle.Bold),
                BackColor = Color.FromArgb(254, 243, 199),
                ForeColor = BrandAmber
            };
            _lblCountdown = new Label
            {
                Text = "Stopped",
                Location = new Point(210, 16),
                Size = new Size(176, 22),
                TextAlign = ContentAlignment.MiddleRight,
                Font = new Font("Segoe UI", 10f, FontStyle.Bold),
                ForeColor = BrandNavy
            };
            _lblErrorDetail = new Label
            {
                Text = "",
                Location = new Point(16, 42),
                Size = new Size(370, 20),
                ForeColor = BrandRed,
                Font = new Font("Segoe UI", 9f, FontStyle.Bold),
                Visible = false
            };

            _btnLogin = new Button
            {
                Text = "Login",
                Location = new Point(16, 68),
                Size = new Size(178, 42),
                FlatStyle = FlatStyle.Flat,
                BackColor = BrandCyanDark,
                ForeColor = Color.White,
                Font = new Font("Segoe UI", 10.5f, FontStyle.Bold),
                Cursor = Cursors.Hand
            };
            _btnLogin.FlatAppearance.BorderSize = 0;
            _btnLogin.Click += async (s, e) => await OnLoginClickedAsync();

            _btnStop = new Button
            {
                Text = "Stop",
                Location = new Point(210, 68),
                Size = new Size(176, 42),
                FlatStyle = FlatStyle.Flat,
                BackColor = Color.White,
                ForeColor = BrandRed,
                Font = new Font("Segoe UI", 10.5f, FontStyle.Bold),
                Cursor = Cursors.Hand
            };
            _btnStop.FlatAppearance.BorderColor = BrandRed;
            _btnStop.FlatAppearance.BorderSize = 1;
            _btnStop.Click += (s, e) => OnStopClicked();

            var sep = new Panel
            {
                Location = new Point(16, 122),
                Size = new Size(370, 1),
                BackColor = CardStroke
            };

            _lblWifiSignal = new Label
            {
                Text = "Checking Wi-Fi...",
                Location = new Point(16, 134),
                Size = new Size(256, 30),
                TextAlign = ContentAlignment.MiddleLeft,
                ForeColor = TextSecondary,
                Font = new Font("Segoe UI", 8.5f)
            };

            _btnSelectWifi = new Button
            {
                Text = "Select Wi-Fi",
                Location = new Point(278, 132),
                Size = new Size(108, 32),
                FlatStyle = FlatStyle.Flat,
                BackColor = Color.FromArgb(226, 232, 240),
                ForeColor = BrandNavy,
                Font = new Font("Segoe UI", 8.5f, FontStyle.Bold),
                Cursor = Cursors.Hand
            };
            _btnSelectWifi.FlatAppearance.BorderSize = 0;
            _btnSelectWifi.Click += (s, e) => ShowWifiPickerDialog();

            card1.Controls.AddRange(new Control[]
            {
                _lblStateBadge, _lblCountdown, _lblErrorDetail,
                _btnLogin, _btnStop, sep, _lblWifiSignal, _btnSelectWifi
            });
            Controls.Add(card1);

            // Big Center Animated Circle
            _circlePanel = new BufferedCirclePanel
            {
                Location = new Point(155, 282),
                Size = new Size(130, 130),
                BackColor = SurfaceBg
            };
            _circlePanel.Paint += PaintStatusCircle;

            _lblCircleStatus = new Label
            {
                Text = "Stopped",
                Location = new Point(40, 416),
                Size = new Size(360, 24),
                TextAlign = ContentAlignment.MiddleCenter,
                Font = new Font("Segoe UI", 10.5f, FontStyle.Bold),
                ForeColor = TextSecondary
            };
            Controls.Add(_circlePanel);
            Controls.Add(_lblCircleStatus);

            // Card 2: Save WiFi Credential
            var card2 = CreateCardPanel(new Point(18, 452), new Size(404, 218));
            var lblCredHeader = new Label
            {
                Text = "Save WiFi Credential",
                Location = new Point(16, 14),
                AutoSize = true,
                Font = new Font("Segoe UI", 11.5f, FontStyle.Bold),
                ForeColor = BrandNavy
            };

            var lblUser = new Label
            {
                Text = "Username",
                Location = new Point(16, 46),
                AutoSize = true,
                ForeColor = TextSecondary,
                Font = new Font("Segoe UI", 8.5f, FontStyle.Bold)
            };
            _txtUsername = new TextBox
            {
                Location = new Point(16, 65),
                Size = new Size(370, 28),
                BorderStyle = BorderStyle.FixedSingle,
                Font = new Font("Segoe UI", 10.5f)
            };

            var lblPass = new Label
            {
                Text = "Password",
                Location = new Point(16, 100),
                AutoSize = true,
                ForeColor = TextSecondary,
                Font = new Font("Segoe UI", 8.5f, FontStyle.Bold)
            };
            _txtPassword = new TextBox
            {
                Location = new Point(16, 119),
                Size = new Size(310, 28),
                BorderStyle = BorderStyle.FixedSingle,
                Font = new Font("Segoe UI", 10.5f),
                UseSystemPasswordChar = true
            };

            _btnTogglePass = new Button
            {
                Text = "Show",
                Location = new Point(330, 118),
                Size = new Size(56, 29),
                FlatStyle = FlatStyle.Flat,
                BackColor = Color.FromArgb(241, 245, 249),
                ForeColor = BrandNavy,
                Font = new Font("Segoe UI", 8.5f, FontStyle.Bold),
                Cursor = Cursors.Hand
            };
            _btnTogglePass.FlatAppearance.BorderColor = CardStroke;
            _btnTogglePass.Click += (s, e) =>
            {
                _txtPassword.UseSystemPasswordChar = !_txtPassword.UseSystemPasswordChar;
                _btnTogglePass.Text = _txtPassword.UseSystemPasswordChar ? "Show" : "Hide";
            };

            _btnSaveCredential = new Button
            {
                Text = "Save Credential",
                Location = new Point(16, 160),
                Size = new Size(370, 44),
                FlatStyle = FlatStyle.Flat,
                BackColor = BrandNavy,
                ForeColor = Color.White,
                Font = new Font("Segoe UI", 10.5f, FontStyle.Bold),
                Cursor = Cursors.Hand
            };
            _btnSaveCredential.FlatAppearance.BorderSize = 0;
            _btnSaveCredential.Click += async (s, e) => await OnSaveCredentialClickedAsync();

            card2.Controls.AddRange(new Control[]
            {
                lblCredHeader, lblUser, _txtUsername, lblPass, _txtPassword, _btnTogglePass, _btnSaveCredential
            });
            Controls.Add(card2);
        }

        private Panel CreateCardPanel(Point location, Size size)
        {
            var panel = new Panel
            {
                Location = location,
                Size = size,
                BackColor = Color.White
            };
            panel.Paint += (s, e) =>
            {
                e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
                var rect = new Rectangle(0, 0, panel.Width - 1, panel.Height - 1);
                using (var pen = new Pen(CardStroke, 1f))
                {
                    e.Graphics.DrawRectangle(pen, rect);
                }
            };
            return panel;
        }

        private void SetupTray()
        {
            var menu = new ContextMenuStrip();
            menu.Items.Add("Open MANUU WIFI", null, (s, e) => RestoreFromTray());
            menu.Items.Add("Login", null, async (s, e) => await OnLoginClickedAsync());
            menu.Items.Add("Stop", null, (s, e) => OnStopClicked());
            menu.Items.Add("-");
            menu.Items.Add("Exit", null, (s, e) =>
            {
                _forceExit = true;
                _trayIcon.Visible = false;
                Close();
            });

            _trayIcon = new NotifyIcon
            {
                Icon = Icon,
                Text = "MANUU WIFI LOGIN",
                Visible = true,
                ContextMenuStrip = menu
            };
            _trayIcon.DoubleClick += (s, e) => RestoreFromTray();
        }

        private void RestoreFromTray()
        {
            Show();
            WindowState = FormWindowState.Normal;
            Activate();
        }

        protected override void OnFormClosing(FormClosingEventArgs e)
        {
            if (!_forceExit && e.CloseReason == CloseReason.UserClosing)
            {
                e.Cancel = true;
                Hide();
                _trayIcon.ShowBalloonTip(1500, "MANUU WIFI LOGIN", "Running in background tray.", ToolTipIcon.Info);
                return;
            }
            NetworkChange.NetworkAddressChanged -= OnNetworkAddressChanged;
            _uiTimer.Stop();
            _keepAliveTimer.Stop();
            _roamTimer.Stop();
            _trayIcon.Visible = false;
            _trayIcon.Dispose();
            base.OnFormClosing(e);
        }

        private void OnUiTick(object sender, EventArgs e)
        {
            if (_state == AuthState.Connecting)
            {
                _spinnerAngle = (_spinnerAngle + 10) % 360;
                _circlePanel.Invalidate();
            }
            RenderCountdown();
        }

        private void PaintStatusCircle(object sender, PaintEventArgs e)
        {
            e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
            var outer = new Rectangle(8, 8, _circlePanel.Width - 16, _circlePanel.Height - 16);

            if (_state == AuthState.Connected)
            {
                using (var br = new LinearGradientBrush(outer, BrandGreen, BrandGreenDark, 135f))
                {
                    e.Graphics.FillEllipse(br, outer);
                }
                using (var ringPen = new Pen(Color.FromArgb(52, 211, 153), 4f))
                {
                    e.Graphics.DrawEllipse(ringPen, outer);
                }
                // White checkmark
                using (var checkPen = new Pen(Color.White, 6f) { StartCap = LineCap.Round, EndCap = LineCap.Round, LineJoin = LineJoin.Round })
                {
                    int cx = _circlePanel.Width / 2;
                    int cy = _circlePanel.Height / 2;
                    e.Graphics.DrawLines(checkPen, new[]
                    {
                        new Point(cx - 20, cy + 2),
                        new Point(cx - 5, cy + 16),
                        new Point(cx + 22, cy - 14)
                    });
                }
            }
            else if (_state == AuthState.Connecting)
            {
                using (var bg = new SolidBrush(BrandNavy))
                {
                    e.Graphics.FillEllipse(bg, outer);
                }
                using (var trackPen = new Pen(Color.FromArgb(215, 230, 245), 7f))
                {
                    e.Graphics.DrawEllipse(trackPen, outer);
                }
                using (var arcPen = new Pen(BrandCyan, 7f) { StartCap = LineCap.Round, EndCap = LineCap.Round })
                {
                    e.Graphics.DrawArc(arcPen, outer, _spinnerAngle, 110);
                }
                DrawWifiGlyph(e.Graphics, _circlePanel.Width / 2, _circlePanel.Height / 2 + 8, BrandCyan);
            }
            else if (_state == AuthState.Error)
            {
                using (var bg = new SolidBrush(Color.FromArgb(254, 242, 242)))
                {
                    e.Graphics.FillEllipse(bg, outer);
                }
                using (var pen = new Pen(BrandRed, 4f))
                {
                    e.Graphics.DrawEllipse(pen, outer);
                }
                DrawWifiGlyph(e.Graphics, _circlePanel.Width / 2, _circlePanel.Height / 2 + 8, BrandRed);
            }
            else
            {
                using (var bg = new SolidBrush(Color.White))
                {
                    e.Graphics.FillEllipse(bg, outer);
                }
                using (var pen = new Pen(Color.FromArgb(203, 213, 225), 4f))
                {
                    e.Graphics.DrawEllipse(pen, outer);
                }
                DrawWifiGlyph(e.Graphics, _circlePanel.Width / 2, _circlePanel.Height / 2 + 8, TextSecondary);
            }
        }

        private void DrawWifiGlyph(Graphics g, int cx, int baseY, Color color)
        {
            using (var pen = new Pen(color, 3.5f) { StartCap = LineCap.Round, EndCap = LineCap.Round })
            {
                g.DrawArc(pen, cx - 22, baseY - 26, 44, 44, 225, 90);
                g.DrawArc(pen, cx - 13, baseY - 17, 26, 26, 225, 90);
            }
            using (var br = new SolidBrush(color))
            {
                g.FillEllipse(br, cx - 4, baseY - 4, 8, 8);
            }
        }

        private async Task OnSaveCredentialClickedAsync()
        {
            string user = (_txtUsername.Text ?? "").Trim();
            string pass = _txtPassword.Text ?? "";
            if (string.IsNullOrEmpty(user) || string.IsNullOrEmpty(pass))
            {
                MessageBox.Show(this, "Please enter username and password.", "MANUU WIFI LOGIN",
                    MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return;
            }

            bool changed = !string.Equals(user, SecureStore.Username, StringComparison.Ordinal) ||
                           !string.Equals(pass, SecureStore.Password, StringComparison.Ordinal);
            bool alreadyActive = _serviceEnabled && (_state == AuthState.Connected || _state == AuthState.Connecting);

            SecureStore.SaveCredentials(user, pass);

            if (!alreadyActive)
            {
                await StartOrLoginAsync(forceLogoutFirst: false);
            }
            else if (changed)
            {
                await StartOrLoginAsync(forceLogoutFirst: true);
            }
            else
            {
                MessageBox.Show(this, "Credential already saved & connected.", "MANUU WIFI LOGIN",
                    MessageBoxButtons.OK, MessageBoxIcon.Information);
            }
        }

        private async Task OnLoginClickedAsync()
        {
            if (_state == AuthState.Connected || _state == AuthState.Connecting) return;

            string enteredUser = (_txtUsername.Text ?? "").Trim();
            string enteredPass = _txtPassword.Text ?? "";
            if (!string.IsNullOrEmpty(enteredUser) && !string.IsNullOrEmpty(enteredPass))
            {
                SecureStore.SaveCredentials(enteredUser, enteredPass);
            }
            else if (!SecureStore.HasCredentials)
            {
                MessageBox.Show(this, "Enter username and password first.", "MANUU WIFI LOGIN",
                    MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return;
            }

            await StartOrLoginAsync(forceLogoutFirst: false);
        }

        private void OnStopClicked()
        {
            if (!_serviceEnabled && _state == AuthState.Stopped) return;
            _serviceEnabled = false;
            _credentialsRejected = false;
            _keepAliveTimer.Stop();
            _keepAliveUrl = null;
            _logoutUrl = null;
            _expiresAtUtc = DateTime.MinValue;
            _state = AuthState.Stopped;
            _statusDetail = "";
            UpdateUiState();
        }

        private async Task StartOrLoginAsync(bool forceLogoutFirst)
        {
            _credentialsRejected = false;
            _serviceEnabled = true;
            _state = AuthState.Connecting;
            _statusDetail = "";
            _keepAliveTimer.Stop();
            _keepAliveTimer.Start();
            UpdateUiState();

            if (forceLogoutFirst)
            {
                string oldLogout = _logoutUrl;
                string oldKeep = _keepAliveUrl;
                _keepAliveUrl = null;
                _logoutUrl = null;
                await Task.Run(() => FortiGatePortalClient.Logout(oldLogout, oldKeep));
            }

            await RunPortalCheckAsync();
        }

        private async Task RunPortalCheckAsync()
        {
            await _authLock.WaitAsync();
            try
            {
                if (!_serviceEnabled || !SecureStore.HasCredentials) return;

                _state = AuthState.Connecting;
                _statusDetail = "";
                SafeInvoke(UpdateUiState);

                string user = SecureStore.Username;
                string pass = SecureStore.Password;
                string keep = _keepAliveUrl;

                var result = await Task.Run(() =>
                    FortiGatePortalClient.EnsureConnectedAndKeepAlive(user, pass, keep));

                if (!_serviceEnabled) return;

                if (result.State == AuthState.Connected)
                {
                    _credentialsRejected = false;
                    if (!string.IsNullOrEmpty(result.KeepAliveUrl)) _keepAliveUrl = result.KeepAliveUrl;
                    if (!string.IsNullOrEmpty(result.LogoutUrl)) _logoutUrl = result.LogoutUrl;
                    _expiresAtUtc = DateTime.UtcNow.AddSeconds(result.RemainingSeconds > 0 ? result.RemainingSeconds : 10800);
                    _state = AuthState.Connected;
                    _statusDetail = "";

                    if (result.ConfirmedCampusPortal)
                    {
                        var wifi = WifiMonitor.GetCurrentWifi();
                        if (wifi != null) SecureStore.AddKnownCampusSsid(wifi.Ssid);
                    }
                }
                else
                {
                    if (result.Message.IndexOf("Invalid", StringComparison.OrdinalIgnoreCase) >= 0)
                        _credentialsRejected = true;
                    _serviceEnabled = false;
                    _keepAliveTimer.Stop();
                    _state = AuthState.Error;
                    _statusDetail = result.Message;
                    _expiresAtUtc = DateTime.MinValue;
                }

                SafeInvoke(() =>
                {
                    UpdateUiState();
                    RefreshWifiSignalSummary();
                });
            }
            finally
            {
                _authLock.Release();
            }
        }

        private void OnNetworkAddressChanged(object sender, EventArgs e)
        {
            if (!_serviceEnabled || _credentialsRejected) return;
            SafeInvoke(async () =>
            {
                RefreshWifiSignalSummary();
                await Task.Delay(1000);
                if (_serviceEnabled && !_credentialsRejected)
                    await RunPortalCheckAsync();
            });
        }

        private async void OnRoamCheckTick(object sender, EventArgs e)
        {
            try
            {
                var wifi = await Task.Run(() => WifiMonitor.GetCurrentWifi());
                RefreshWifiSignalSummary(wifi);

                if (!_serviceEnabled || _credentialsRejected || wifi == null) return;

                bool bssidChanged = !string.IsNullOrEmpty(_lastBssid) &&
                                    !string.Equals(_lastBssid, wifi.Bssid, StringComparison.OrdinalIgnoreCase);
                _lastBssid = wifi.Bssid ?? "";

                if (bssidChanged)
                {
                    await RunPortalCheckAsync();
                    return;
                }

                // Auto-switch ONLY if on verified MANUU Wi-Fi and signal drops low.
                if (wifi.IsLowSignal && SecureStore.IsKnownOrManuuSsid(wifi.Ssid))
                {
                    var stronger = await Task.Run(() => WifiMonitor.FindStrongerCampusAlternative(wifi));
                    if (stronger != null)
                    {
                        await Task.Run(() => WifiMonitor.ConnectToSsid(stronger.Ssid));
                    }
                }
            }
            catch
            {
            }
        }

        private void RefreshWifiSignalSummary(CurrentWifiInfo cached = null)
        {
            try
            {
                var wifi = cached ?? WifiMonitor.GetCurrentWifi();
                if (wifi == null)
                {
                    _lblWifiSignal.Text = "No Wi-Fi connected";
                    _lblWifiSignal.ForeColor = TextSecondary;
                }
                else
                {
                    _lblWifiSignal.Text = string.Format("{0} • {1} • {2}% ({3})",
                        wifi.Ssid, wifi.Band, wifi.SignalPercent, wifi.QualityLabel);
                    bool showLow = wifi.IsLowSignal && SecureStore.IsKnownOrManuuSsid(wifi.Ssid);
                    _lblWifiSignal.ForeColor = showLow ? BrandRed : TextSecondary;
                }
            }
            catch
            {
            }
        }

        private void ShowWifiPickerDialog()
        {
            var current = WifiMonitor.GetCurrentWifi();
            var list = WifiMonitor.ScanNetworks();
            if (list.Count == 0)
            {
                MessageBox.Show(this, "No Wi-Fi networks found. Make sure Wi-Fi is turned ON.",
                    "Select Wi-Fi", MessageBoxButtons.OK, MessageBoxIcon.Information);
                return;
            }

            using (var dlg = new Form())
            {
                dlg.Text = "Select Wi-Fi Network";
                dlg.ClientSize = new Size(380, 320);
                dlg.FormBorderStyle = FormBorderStyle.FixedDialog;
                dlg.MaximizeBox = false;
                dlg.MinimizeBox = false;
                dlg.StartPosition = FormStartPosition.CenterParent;

                var lb = new ListBox
                {
                    Dock = DockStyle.Fill,
                    Font = new Font("Segoe UI", 9.5f),
                    ItemHeight = 24
                };
                foreach (var item in list)
                {
                    string mark = current != null && item.Ssid.Equals(current.Ssid, StringComparison.OrdinalIgnoreCase)
                        ? " [Current]" : "";
                    lb.Items.Add(string.Format("{0}{1}  —  {2} • {3}% ({4})",
                        item.Ssid, mark, item.Band, item.SignalPercent, item.Security));
                }

                var btnConnect = new Button
                {
                    Text = "Connect Selected Wi-Fi",
                    Dock = DockStyle.Bottom,
                    Height = 40,
                    FlatStyle = FlatStyle.Flat,
                    BackColor = BrandNavy,
                    ForeColor = Color.White,
                    Font = new Font("Segoe UI", 9.5f, FontStyle.Bold)
                };
                btnConnect.Click += async (s, e) =>
                {
                    if (lb.SelectedIndex < 0) return;
                    var chosen = list[lb.SelectedIndex];
                    if (current != null &&
                        chosen.Ssid.Equals(current.Ssid, StringComparison.OrdinalIgnoreCase) &&
                        !current.IsLowSignal)
                    {
                        MessageBox.Show(dlg, chosen.Ssid + " is working well (" + chosen.Band + ", " + chosen.SignalPercent + "%).",
                            "Select Wi-Fi", MessageBoxButtons.OK, MessageBoxIcon.Information);
                        dlg.Close();
                        return;
                    }

                    bool ok = WifiMonitor.ConnectToSsid(chosen.Ssid);
                    if (!ok)
                    {
                        MessageBox.Show(dlg, "Could not switch automatically (connect once in Windows Wi-Fi settings if it requires a Wi-Fi key).",
                            "Select Wi-Fi", MessageBoxButtons.OK, MessageBoxIcon.Information);
                    }
                    dlg.Close();
                    await Task.Delay(1500);
                    RefreshWifiSignalSummary();
                    if (_serviceEnabled) await RunPortalCheckAsync();
                };

                dlg.Controls.Add(lb);
                dlg.Controls.Add(btnConnect);
                dlg.ShowDialog(this);
            }
        }

        private void OpenWebsite()
        {
            try
            {
                Process.Start(new ProcessStartInfo
                {
                    FileName = "https://manuuwifi.vercel.app/",
                    UseShellExecute = true
                });
            }
            catch
            {
            }
        }

        private void ShowHelpDialog()
        {
            string help =
                "How to Use:\r\n\r\n" +
                "1. Connect your laptop/PC to MANUU Campus Wi-Fi (or click Select Wi-Fi to pick the strongest 5 GHz / high-signal Wi-Fi).\r\n" +
                "2. Enter your Username and Password, then click Save Credential.\r\n" +
                "3. When the center circle turns green, you are Connected. The app keeps your session active automatically before the 3-hour limit and re-logs in across rooms.\r\n" +
                "4. Click Stop to pause auto-login, or Login to reconnect when stopped.\r\n" +
                "5. Closing the window minimizes to the system tray; right-click the tray icon to Exit.\r\n\r\n" +
                "Privacy & License Policy:\r\n\r\n" +
                "• 100% Offline: Credentials are encrypted locally via Windows DPAPI and sent only to the local MANUU firewall (10.140.0.100:1000).\r\n" +
                "• Permitted Use: Intended for authorized MANUU campus Wi-Fi users. Provided as-is without warranty.\r\n\r\n" +
                "Author: Hayat";

            MessageBox.Show(this, help, "Help & Policy", MessageBoxButtons.OK, MessageBoxIcon.Information);
        }

        private void UpdateUiState()
        {
            bool activeOrConnecting = _state == AuthState.Connected || _state == AuthState.Connecting;

            _btnLogin.Enabled = !activeOrConnecting;
            _btnLogin.BackColor = activeOrConnecting ? Color.FromArgb(148, 163, 184) : BrandCyanDark;

            _btnStop.Enabled = activeOrConnecting;
            _btnStop.ForeColor = activeOrConnecting ? BrandRed : Color.FromArgb(148, 163, 184);
            _btnStop.FlatAppearance.BorderColor = activeOrConnecting ? BrandRed : Color.FromArgb(203, 213, 225);

            if (_state == AuthState.Connected)
            {
                _lblStateBadge.Text = "ACTIVE";
                _lblStateBadge.BackColor = Color.FromArgb(209, 250, 229);
                _lblStateBadge.ForeColor = BrandGreenDark;
                _lblCircleStatus.Text = "Connected";
                _lblCircleStatus.ForeColor = BrandGreenDark;
                _lblErrorDetail.Visible = false;
            }
            else if (_state == AuthState.Connecting)
            {
                _lblStateBadge.Text = "CONNECTING";
                _lblStateBadge.BackColor = Color.FromArgb(254, 243, 199);
                _lblStateBadge.ForeColor = BrandAmber;
                _lblCircleStatus.Text = "Connecting...";
                _lblCircleStatus.ForeColor = BrandCyanDark;
                _lblErrorDetail.Visible = false;
            }
            else if (_state == AuthState.Error)
            {
                _lblStateBadge.Text = "ERROR";
                _lblStateBadge.BackColor = Color.FromArgb(254, 226, 226);
                _lblStateBadge.ForeColor = BrandRed;
                _lblCircleStatus.Text = _statusDetail;
                _lblCircleStatus.ForeColor = BrandRed;
                _lblErrorDetail.Text = _statusDetail;
                _lblErrorDetail.Visible = true;
            }
            else
            {
                _lblStateBadge.Text = "STOPPED";
                _lblStateBadge.BackColor = Color.FromArgb(254, 243, 199);
                _lblStateBadge.ForeColor = BrandAmber;
                _lblCircleStatus.Text = "Stopped";
                _lblCircleStatus.ForeColor = TextSecondary;
                _lblErrorDetail.Visible = false;
            }

            _circlePanel.Invalidate();
            RenderCountdown();
        }

        private void RenderCountdown()
        {
            if (!_serviceEnabled)
            {
                _lblCountdown.Text = "Stopped";
                return;
            }
            var rem = _expiresAtUtc - DateTime.UtcNow;
            if (rem.TotalSeconds > 0)
            {
                _lblCountdown.Text = string.Format("{0:00}:{1:00}:{2:00}", (int)rem.TotalHours, rem.Minutes, rem.Seconds);
            }
            else
            {
                _lblCountdown.Text = "--:--:--";
            }
        }

        private void SafeInvoke(Action action)
        {
            if (IsDisposed) return;
            if (InvokeRequired)
            {
                try { BeginInvoke(action); } catch { }
            }
            else
            {
                action();
            }
        }

        private static void DrawLogo(Graphics g, Rectangle bounds)
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            int x = bounds.X, y = bounds.Y, w = bounds.Width, h = bounds.Height;
            var shield = new[]
            {
                new PointF(x + w * 0.50f, y + h * 0.06f),
                new PointF(x + w * 0.88f, y + h * 0.21f),
                new PointF(x + w * 0.88f, y + h * 0.50f),
                new PointF(x + w * 0.72f, y + h * 0.82f),
                new PointF(x + w * 0.50f, y + h * 0.96f),
                new PointF(x + w * 0.28f, y + h * 0.82f),
                new PointF(x + w * 0.12f, y + h * 0.50f),
                new PointF(x + w * 0.12f, y + h * 0.21f)
            };
            using (var fill = new SolidBrush(Color.FromArgb(22, 58, 99)))
            using (var stroke = new Pen(Color.FromArgb(56, 189, 248), 1.8f))
            {
                g.FillPolygon(fill, shield);
                g.DrawPolygon(stroke, shield);
            }
            using (var p1 = new Pen(Color.FromArgb(56, 189, 248), 2.5f) { StartCap = LineCap.Round, EndCap = LineCap.Round })
            using (var p2 = new Pen(Color.White, 2.5f) { StartCap = LineCap.Round, EndCap = LineCap.Round })
            {
                g.DrawArc(p1, x + w * 0.25f, y + h * 0.30f, w * 0.50f, h * 0.34f, 220, 100);
                g.DrawArc(p2, x + w * 0.34f, y + h * 0.42f, w * 0.32f, h * 0.22f, 220, 100);
            }
            var bolt = new[]
            {
                new PointF(x + w * 0.53f, y + h * 0.56f),
                new PointF(x + w * 0.41f, y + h * 0.72f),
                new PointF(x + w * 0.49f, y + h * 0.72f),
                new PointF(x + w * 0.46f, y + h * 0.85f),
                new PointF(x + w * 0.60f, y + h * 0.67f),
                new PointF(x + w * 0.51f, y + h * 0.67f)
            };
            using (var boltFill = new SolidBrush(Color.FromArgb(16, 185, 129)))
            {
                g.FillPolygon(boltFill, bolt);
            }
        }

        private static Icon CreateAppIcon()
        {
            using (var bmp = new Bitmap(64, 64))
            using (var g = Graphics.FromImage(bmp))
            {
                g.SmoothingMode = SmoothingMode.AntiAlias;
                using (var bg = new LinearGradientBrush(new Rectangle(0, 0, 64, 64),
                    Color.FromArgb(11, 31, 58), Color.FromArgb(21, 62, 110), 135f))
                {
                    g.FillRectangle(bg, 0, 0, 64, 64);
                }
                DrawLogo(g, new Rectangle(6, 6, 52, 52));
                return Icon.FromHandle(bmp.GetHicon());
            }
        }
    }

    internal sealed class BufferedCirclePanel : Panel
    {
        public BufferedCirclePanel()
        {
            DoubleBuffered = true;
            SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.UserPaint | ControlStyles.OptimizedDoubleBuffer, true);
        }
    }
}
