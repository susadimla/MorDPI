using System;
using System.Diagnostics;
using System.Reflection;
using System.Runtime.InteropServices;
using Microsoft.Win32;

namespace MorDPI
{
    // Windows'un proxy ayarını açar ve kapanışta eski hâline döndürür.
    // Program zorla kapatılırsa bekçi süreç, elektrik giderse bir sonraki oturum açılışı geri yükler.
    static class SystemProxy
    {
        public static string SettingsKey = @"Software\Microsoft\Windows\CurrentVersion\Internet Settings";
        public static string RunOnceKey = @"Software\Microsoft\Windows\CurrentVersion\RunOnce";
        public static string AppKey = @"Software\MorDPI";
        public static bool UseGuard = true;

        const string Local = "localhost;127.*;10.*;192.168.*;172.16.*;172.17.*;172.18.*;172.19.*;172.20.*;172.21.*;172.22.*;172.23.*;172.24.*;172.25.*;172.26.*;172.27.*;172.28.*;172.29.*;172.30.*;172.31.*;169.254.*;*.local;<local>";
        static readonly string[] names = { "ProxyEnable", "ProxyServer", "ProxyOverride", "AutoConfigURL" };
        static readonly object gate = new object();
        static Process guard;

        [DllImport("wininet.dll")]
        static extern bool InternetSetOption(IntPtr h, int option, IntPtr buffer, int length);

        public static void Enable(int port)
        {
            lock (gate)
            {
                Restore();
                string ours = "127.0.0.1:" + port;
                using (RegistryKey set = Registry.CurrentUser.CreateSubKey(SettingsKey))
                using (RegistryKey app = Registry.CurrentUser.CreateSubKey(AppKey))
                {
                    foreach (string n in names)
                    {
                        object v = set.GetValue(n);
                        if (v == null) app.DeleteValue("Eski." + n, false);
                        else app.SetValue("Eski." + n, v, set.GetValueKind(n));
                    }
                    app.SetValue("Etkin", ours);
                    using (RegistryKey once = Registry.CurrentUser.CreateSubKey(RunOnceKey))
                        once.SetValue("MorDPI", "\"" + Exe + "\" --restore");

                    string old = set.GetValue("ProxyOverride") as string;
                    set.SetValue("ProxyServer", ours);
                    set.SetValue("ProxyOverride", string.IsNullOrEmpty(old) ? Local : old.TrimEnd(';') + ";" + Local);
                    set.DeleteValue("AutoConfigURL", false);
                    set.SetValue("ProxyEnable", 1, RegistryValueKind.DWord);
                }
                Notify();
                if (UseGuard && (guard == null || guard.HasExited))
                    guard = Process.Start(new ProcessStartInfo(Exe, "--guard " + Process.GetCurrentProcess().Id) { UseShellExecute = false });
            }
        }

        public static void Restore()
        {
            lock (gate)
            {
                using (RegistryKey app = Registry.CurrentUser.OpenSubKey(AppKey, true))
                {
                    if (app == null) return;
                    string ours = app.GetValue("Etkin") as string;
                    if (ours == null) return;
                    using (RegistryKey set = Registry.CurrentUser.CreateSubKey(SettingsKey))
                    {
                        // Bu arada başka bir program proxy'yi değiştirdiyse onun ayarına dokunma.
                        if ((set.GetValue("ProxyServer") as string) == ours)
                            foreach (string n in names)
                            {
                                object v = app.GetValue("Eski." + n);
                                if (v == null) set.DeleteValue(n, false);
                                else set.SetValue(n, v, app.GetValueKind("Eski." + n));
                            }
                    }
                    foreach (string n in names) app.DeleteValue("Eski." + n, false);
                    app.DeleteValue("Etkin", false);
                }
                using (RegistryKey once = Registry.CurrentUser.OpenSubKey(RunOnceKey, true))
                    if (once != null) once.DeleteValue("MorDPI", false);
                Notify();
            }
        }

        public static void Guard(int pid)
        {
            try { using (Process p = Process.GetProcessById(pid)) p.WaitForExit(); }
            catch (ArgumentException) { }
            Restore();
        }

        public static bool AutoStart
        {
            get { using (RegistryKey k = Registry.CurrentUser.OpenSubKey(AppKey)) return k != null && Equals(k.GetValue("OtomatikBaslat"), 1); }
            set { using (RegistryKey k = Registry.CurrentUser.CreateSubKey(AppKey)) k.SetValue("OtomatikBaslat", value ? 1 : 0, RegistryValueKind.DWord); }
        }

        static string Exe { get { return Assembly.GetExecutingAssembly().Location; } }

        static void Notify()
        {
            InternetSetOption(IntPtr.Zero, 39, IntPtr.Zero, 0); // ayarlar değişti
            InternetSetOption(IntPtr.Zero, 37, IntPtr.Zero, 0); // yeniden oku
        }
    }
}
