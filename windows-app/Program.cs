using System;
using System.Threading;
using System.Windows.Forms;

namespace ManuuWifiDesktop
{
    internal static class Program
    {
        [STAThread]
        private static void Main()
        {
            bool createdNew;
            using (var mutex = new Mutex(true, "MANUUWiFiAutoLoginDesktopMutex", out createdNew))
            {
                if (!createdNew)
                {
                    MessageBox.Show("MANUU WIFI LOGIN is already running (check the system tray).",
                        "MANUU WIFI LOGIN", MessageBoxButtons.OK, MessageBoxIcon.Information);
                    return;
                }

                Application.EnableVisualStyles();
                Application.SetCompatibleTextRenderingDefault(false);
                Application.Run(new MainForm());
            }
        }
    }
}
