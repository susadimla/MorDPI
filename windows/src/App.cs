using System;
using System.Globalization;
using System.IO;
using System.Net.NetworkInformation;
using System.Reflection;
using System.Runtime;
using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using System.Runtime.Versioning;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Interop;
using System.Windows.Markup;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Shapes;
using System.Windows.Threading;
using Forms = System.Windows.Forms;
using Path = System.Windows.Shapes.Path;

[assembly: AssemblyTitle("MorDPI")]
[assembly: AssemblyProduct("MorDPI")]
[assembly: AssemblyVersion("1.0.0.0")]
[assembly: AssemblyFileVersion("1.0.0.0")]
[assembly: TargetFramework(".NETFramework,Version=v4.8")]

namespace MorDPI
{
    static class Program
    {
        [STAThread]
        static int Main(string[] args)
        {
            if (args.Length == 2 && args[0] == "--guard") { SystemProxy.Guard(int.Parse(args[1])); return 0; }
            if (args.Length == 1 && args[0] == "--restore") { SystemProxy.Restore(); return 0; }
            return RunUi();
        }

        // Ayrı yöntem: bekçi süreç arayüz kitaplıklarını hiç yüklemesin.
        [MethodImpl(MethodImplOptions.NoInlining)]
        static int RunUi()
        {
            bool first;
            using (new Mutex(true, "MorDPI.Tek", out first))
            using (var show = new EventWaitHandle(false, EventResetMode.AutoReset, "MorDPI.Goster"))
            {
                if (!first) { show.Set(); return 0; }

                SystemProxy.Restore();      // önceki oturum yarım kaldıysa
                GCSettings.LatencyMode = GCLatencyMode.SustainedLowLatency;
                ThreadPool.SetMinThreads(16, 16);
                // Arayüz neredeyse hep durağan; ekran kartını kullanmamak belleği düşürür, oyunlara yer bırakır.
                RenderOptions.ProcessRenderMode = RenderMode.SoftwareOnly;

                var app = new Application { ShutdownMode = ShutdownMode.OnMainWindowClose };
                var ui = new MainUi();
                app.DispatcherUnhandledException += (s, e) => ui.TurnOff();
                AppDomain.CurrentDomain.UnhandledException += (s, e) => SystemProxy.Restore();
                app.SessionEnding += (s, e) => ui.TurnOff();
                ThreadPool.RegisterWaitForSingleObject(show, (s, t) => app.Dispatcher.BeginInvoke(new Action(ui.Show)), null, -1, false);
                ui.EnableTray();
                Doh.Warm();                 // düğmeye basılana kadar DNS bağlantısı hazır olsun
                ui.Window.Loaded += (s, e) => { if (SystemProxy.AutoStart) ui.TurnOn(); };
                return app.Run(ui.Window);
            }
        }
    }

    sealed class MainUi
    {
        static readonly CultureInfo tr = CultureInfo.GetCultureInfo("tr-TR");
        static readonly Brush muted = Paint("#A498BC"), lilac = Paint("#C4A1FF"), alarm = Paint("#FF8FB1");

        public readonly Window Window;
        public readonly Engine Engine = new Engine();
        public bool ChangeSystemProxy = true;

        readonly LatencyProbe probe = new LatencyProbe();
        readonly DispatcherTimer timer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        readonly Button power, tryIt;
        readonly TextBlock state, hint, delay, links, data, result;
        readonly TextBox site;
        readonly Ellipse glow, lit;
        readonly Path mark;
        Forms.NotifyIcon tray;
        Forms.MenuItem trayToggle;
        bool measuring, told;

        [DllImport("dwmapi.dll")]
        static extern int DwmSetWindowAttribute(IntPtr window, int attribute, ref int value, int size);

        public MainUi()
        {
            using (Stream s = Assembly.GetExecutingAssembly().GetManifestResourceStream("MainWindow.xaml"))
                Window = (Window)XamlReader.Load(s);

            power = Get<Button>("Power"); tryIt = Get<Button>("Try");
            state = Get<TextBlock>("State"); hint = Get<TextBlock>("Hint"); result = Get<TextBlock>("Result");
            delay = Get<TextBlock>("Delay"); links = Get<TextBlock>("Links"); data = Get<TextBlock>("Data");
            site = Get<TextBox>("Site"); glow = Get<Ellipse>("Glow"); lit = Get<Ellipse>("Lit"); mark = Get<Path>("Mark");

            power.Click += (s, e) => Toggle();
            tryIt.Click += (s, e) => TrySite();
            site.KeyDown += (s, e) => { if (e.Key == System.Windows.Input.Key.Enter) TrySite(); };
            Get<Button>("Quit").Click += (s, e) => Window.Close();
            Get<Button>("Minimize").Click += (s, e) => Minimize();

            var auto = Get<CheckBox>("Auto");
            auto.IsChecked = SystemProxy.AutoStart;
            auto.Click += (s, e) => SystemProxy.AutoStart = auto.IsChecked == true;

            Window.SourceInitialized += (s, e) =>
            {
                int round = 2;
                try { DwmSetWindowAttribute(new WindowInteropHelper(Window).Handle, 33, ref round, 4); } catch (DllNotFoundException) { }
            };
            Window.Closed += (s, e) => { TurnOff(); if (tray != null) tray.Dispose(); };
            timer.Tick += (s, e) => Refresh();
            NetworkChange.NetworkAddressChanged += (s, e) => { Doh.Clear(); if (Engine.Running) Doh.Warm(); };
        }

        T Get<T>(string name) where T : class { return (T)Window.FindName(name); }
        static Brush Paint(string c) { var b = (Brush)new BrushConverter().ConvertFromString(c); b.Freeze(); return b; }

        public void Toggle() { if (Engine.Running) TurnOff(); else TurnOn(); }

        public void TurnOn()
        {
            if (Engine.Running) return;
            try
            {
                Engine.Start();
                if (ChangeSystemProxy) SystemProxy.Enable(Engine.Port);
            }
            catch (Exception e)
            {
                Engine.Stop();
                SystemProxy.Restore();
                state.Text = "Başlatılamadı";
                hint.Text = e.Message;
                return;
            }
            Task.Run(() => { try { probe.Start(Engine); } catch (Exception) { } });
            Paint(true);
            timer.Start();
            Refresh();
        }

        public void TurnOff()
        {
            if (!Engine.Running) return;
            timer.Stop();
            SystemProxy.Restore();      // önce ayar düzelsin, sonra bağlantılar kapansın
            Engine.Stop();
            probe.Stop();
            Paint(false);
        }

        void Paint(bool on)
        {
            state.Text = on ? "Açık" : "Kapalı";
            hint.Text = on ? "Kapatmak için düğmeye tıkla" : "Başlatmak için düğmeye tıkla";
            mark.Stroke = on ? Brushes.White : Paint("#8B3DFF");
            AutomationProperties.SetName(power, on ? "Kapat" : "Başlat");
            var fade = new DoubleAnimation(on ? 1 : 0, TimeSpan.FromMilliseconds(SystemParameters.ClientAreaAnimation ? 260 : 0));
            lit.BeginAnimation(UIElement.OpacityProperty, fade);
            glow.BeginAnimation(UIElement.OpacityProperty, fade);
            result.Text = "Bir sitenin açılıp açılmadığını buradan dene";
            result.Foreground = muted;
            if (!on) delay.Text = links.Text = data.Text = "–";
            if (tray != null) { tray.Text = on ? "MorDPI: açık" : "MorDPI: kapalı"; trayToggle.Text = on ? "Kapat" : "Başlat"; }
        }

        public async void Refresh()
        {
            if (!Window.IsVisible) return;
            links.Text = Engine.Active.ToString(tr);
            data.Text = Size(Engine.Bytes);
            if (measuring) return;
            measuring = true;
            double ms = -1;
            try { ms = await Task.Run(() => probe.Measure()); } catch (Exception) { }
            measuring = false;
            if (ms >= 0 && Engine.Running) delay.Text = ms < 0.01 ? "<0,01 ms" : ms.ToString(ms < 10 ? "0.00" : "0", tr) + " ms";
        }

        static string Size(long b)
        {
            if (b < 1024 * 1024) return (b / 1024).ToString(tr) + " KB";
            double mb = b / 1048576.0;
            return mb < 1024 ? mb.ToString(mb < 10 ? "0.0" : "0", tr) + " MB" : (mb / 1024).ToString("0.0", tr) + " GB";
        }

        public async void TrySite()
        {
            string host = site.Text.Trim().ToLowerInvariant();
            int scheme = host.IndexOf("://", StringComparison.Ordinal);
            if (scheme >= 0) host = host.Substring(scheme + 3);
            host = host.Split('/', '?', ':')[0];
            if (host.Length == 0 || Uri.CheckHostName(host) == UriHostNameType.Unknown)
            {
                Say("Geçerli bir adres yaz, örneğin discord.com", alarm);
                return;
            }
            bool on = Engine.Running;
            tryIt.IsEnabled = false;
            Say(host + " deneniyor…", muted);
            SiteResult r = await SiteCheck.Run(host, on ? Engine.Port : 0);
            tryIt.IsEnabled = true;
            string off = on ? "" : " MorDPI kapalı.";
            if (r.State == SiteState.Opens) Say(host + " açılıyor (" + r.Ms + " ms)." + off, lilac);
            else if (r.State == SiteState.Redirected) Say(host + " başka bir sayfaya yönlendiriliyor." + off, alarm);
            else Say(host + " yanıt vermedi." + off, alarm);
        }

        void Say(string text, Brush color) { result.Text = text; result.Foreground = color; }

        public void EnableTray()
        {
            trayToggle = new Forms.MenuItem("Başlat", (s, e) => Toggle());
            tray = new Forms.NotifyIcon
            {
                Icon = System.Drawing.Icon.ExtractAssociatedIcon(Assembly.GetExecutingAssembly().Location),
                Text = "MorDPI: kapalı",
                Visible = true,
                ContextMenu = new Forms.ContextMenu(new[] { trayToggle, new Forms.MenuItem("Pencereyi göster", (s, e) => Show()), new Forms.MenuItem("-"), new Forms.MenuItem("Çık", (s, e) => Window.Close()) })
            };
            tray.MouseClick += (s, e) => { if (e.Button == Forms.MouseButtons.Left) Show(); };
        }

        // Açıkken saat yanındaki simgeye iner, kapalıyken sıradan küçültme.
        void Minimize()
        {
            if (!Engine.Running || tray == null) { Window.WindowState = WindowState.Minimized; return; }
            Window.Hide();
            if (told) return;
            told = true;
            tray.ShowBalloonTip(3000, "MorDPI çalışmaya devam ediyor", "Pencereyi açmak için saatin yanındaki simgeye tıkla.", Forms.ToolTipIcon.None);
        }

        public void Show()
        {
            Window.Show();
            Window.WindowState = WindowState.Normal;
            Window.Activate();
            if (Engine.Running) Refresh();
        }
    }
}
