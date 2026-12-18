// 오일러 노트: the window. It shows web/app (served by host/main.py on this laptop) in WebView2, starts the
// host when it opens and lets it go when it closes: with the window shut, nothing of it runs.
// Build: build.cmd (the C# compiler that is part of Windows; C# 5)
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.IO.Pipes;
using System.Net;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

static class Program
{
    const string Id = "EulerNote.Desktop";
    [DllImport("user32.dll")] static extern bool AllowSetForegroundWindow(int pid);

    [STAThread]
    static void Main(string[] args)
    {
        bool first;
        using (var one = new Mutex(true, "Local\\" + Id, out first))
        {
            if (!first) { Tell(args); return; }
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            var w = new Window(args);
            var t = new Thread(() => Listen(w)) { IsBackground = true };
            t.Start();
            Application.Run(w);
        }
    }
    /** The window is open already: it comes to the front and opens the files. */
    static void Tell(string[] args)
    {
        AllowSetForegroundWindow(-1);
        try
        {
            using (var p = new NamedPipeClientStream(".", Id, PipeDirection.Out))
            {
                p.Connect(3000);
                var b = Encoding.UTF8.GetBytes(string.Join("\n", args));
                p.Write(b, 0, b.Length);
            }
        }
        catch (Exception) { }
    }
    static void Listen(Window w)
    {
        while (true)
        {
            try
            {
                using (var p = new NamedPipeServerStream(Id, PipeDirection.In))
                {
                    p.WaitForConnection();
                    var s = new StreamReader(p, Encoding.UTF8).ReadToEnd();
                    w.BeginInvoke((Action)(() => w.Come(s.Split(new[] { '\n' }, StringSplitOptions.RemoveEmptyEntries))));
                }
            }
            catch (Exception) { Thread.Sleep(500); }
        }
    }
}

class Window : Form
{
    [DllImport("dwmapi.dll")] static extern int DwmSetWindowAttribute(IntPtr h, int a, ref int v, int n);
    [DllImport("user32.dll")] static extern bool ShowWindow(IntPtr h, int how);
    [DllImport("user32.dll")] static extern bool SetForegroundWindow(IntPtr h);

    readonly string root = Path.GetFullPath(Path.Combine(AppDomain.CurrentDomain.BaseDirectory, ".."));
    readonly Queue<string> files = new Queue<string>();
    readonly System.Windows.Forms.Timer watch = new System.Windows.Forms.Timer { Interval = 5000 };
    WebView2 web;
    NotifyIcon tray;
    Label say;
    PictureBox art;
    string token = "";
    int port = 8765, missed, beat;
    bool dark, ready, keep, leaving, full;
    Rectangle was; FormWindowState wasState;

    public Window(string[] args)
    {
        foreach (var a in args) files.Enqueue(a);
        Text = "오일러 노트";
        Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        AutoScaleMode = AutoScaleMode.None;
        dark = DarkNow();
        BackColor = dark ? Color.FromArgb(15, 15, 17) : Color.White;
        MinimumSize = new Size(720, 520);
        Place();
        art = new PictureBox { Image = Image.FromFile(Path.Combine(root, "web", "shared", "icon-192.png")), SizeMode = PictureBoxSizeMode.Zoom, Size = new Size(96, 96) };
        say = new Label { AutoSize = false, TextAlign = ContentAlignment.MiddleCenter, ForeColor = Color.Gray, Font = new Font("Malgun Gothic", 10f), Visible = false, Height = 80 };
        Controls.Add(art); Controls.Add(say);
        Resize += delegate { Center(); };
        Center();
        watch.Tick += delegate { Watch(); };
        Shown += delegate { Start(); };
        FormClosing += Closing_;
    }
    protected override void OnHandleCreated(EventArgs e) { base.OnHandleCreated(e); Caption(dark); }

    void Center()
    {
        if (art == null || !art.Visible) return;
        art.Location = new Point((ClientSize.Width - art.Width) / 2, (ClientSize.Height - art.Height) / 2 - 20);
        say.SetBounds(20, art.Bottom + 16, ClientSize.Width - 40, 80);
    }
    static bool DarkNow()
    {
        try { return (int)Microsoft.Win32.Registry.GetValue(@"HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize", "AppsUseLightTheme", 1) == 0; }
        catch (Exception) { return false; }
    }
    /** The title bar has the colour of the strip under it. */
    void Caption(bool d)
    {
        dark = d;
        int on = d ? 1 : 0, bar = d ? 0x171515 : 0xF8F4F4, text = d ? 0xACA19B : 0x837873;      // 0xBBGGRR
        DwmSetWindowAttribute(Handle, 20, ref on, 4);
        DwmSetWindowAttribute(Handle, 35, ref bar, 4);
        DwmSetWindowAttribute(Handle, 34, ref bar, 4);
        DwmSetWindowAttribute(Handle, 36, ref text, 4);
    }

    // ---- where the window was
    string PlaceFile { get { return Path.Combine(root, "data", "window.txt"); } }
    void Place()
    {
        var a = Screen.PrimaryScreen.WorkingArea;
        StartPosition = FormStartPosition.Manual;
        Bounds = new Rectangle(a.X + a.Width / 20, a.Y + a.Height / 24, a.Width * 9 / 10, a.Height * 11 / 12);
        try
        {
            var v = Array.ConvertAll(File.ReadAllText(PlaceFile).Split(','), int.Parse);
            var r = new Rectangle(v[0], v[1], v[2], v[3]);
            foreach (var s in Screen.AllScreens)
                if (s.WorkingArea.IntersectsWith(Rectangle.Inflate(r, -80, -80))) { Bounds = r; break; }
            if (v[4] == 1) WindowState = FormWindowState.Maximized;
        }
        catch (Exception) { WindowState = FormWindowState.Maximized; }
    }
    void Remember()
    {
        if (full) return;
        var r = WindowState == FormWindowState.Normal ? Bounds : RestoreBounds;
        try { Directory.CreateDirectory(Path.GetDirectoryName(PlaceFile)); File.WriteAllText(PlaceFile, string.Join(",", r.X, r.Y, r.Width, r.Height, WindowState == FormWindowState.Maximized ? 1 : 0)); }
        catch (Exception) { }
    }

    // ---- the host
    string Base { get { return "http://127.0.0.1:" + port; } }
    string Ask(string path, bool post, int ms)
    {
        var r = (HttpWebRequest)WebRequest.Create(Base + path);
        r.Proxy = null; r.Timeout = ms; r.Headers["X-Key"] = token;
        if (post) { r.Method = "POST"; r.ContentLength = 0; }
        using (var a = r.GetResponse()) using (var s = new StreamReader(a.GetResponseStream(), Encoding.UTF8)) return s.ReadToEnd();
    }
    bool Up() { try { return Ask("/ping", false, 700).Contains("\"v\": 2"); } catch (Exception) { return false; } }
    static string Pythonw()
    {
        try         // (the Python the installer (설치.cmd) put the packages into)
        {
            var f = Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "python.txt");
            if (File.Exists(f)) { var p = File.ReadAllText(f, Encoding.UTF8).Trim(); if (File.Exists(p)) return p; }
        }
        catch (Exception) { }
        foreach (var d in (Environment.GetEnvironmentVariable("PATH") ?? "").Split(';'))
            try { var p = Path.Combine(d.Trim('"', ' '), "pythonw.exe"); if (d.Length > 2 && !d.Contains("WindowsApps") && File.Exists(p)) return p; } catch (Exception) { }
        var local = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Programs", "Python");
        if (Directory.Exists(local)) foreach (var d in Directory.GetDirectories(local, "Python3*")) { var p = Path.Combine(d, "pythonw.exe"); if (File.Exists(p)) return p; }
        return "pythonw.exe";
    }
    bool Host()
    {
        if (Up()) return true;
        var i = new ProcessStartInfo(Pythonw(), "\"" + Path.Combine(root, "host", "main.py") + "\"") { WorkingDirectory = root, UseShellExecute = false, CreateNoWindow = true };
        Process.Start(i).Dispose();
        for (int k = 0; k < 150; k++) { Thread.Sleep(80); if (Up()) return true; }
        return false;
    }
    bool Config()
    {
        try
        {
            var s = File.ReadAllText(Path.Combine(root, "config.json"), Encoding.UTF8);
            token = Regex.Match(s, "\"token\"\\s*:\\s*\"([^\"]+)\"").Groups[1].Value;
            var p = Regex.Match(s, "\"port\"\\s*:\\s*(\\d+)");
            if (p.Success) port = int.Parse(p.Groups[1].Value);
            return token.Length > 0;
        }
        catch (Exception) { return false; }
    }

    async void Start()
    {
        try
        {
            var host = Task.Run(() => Host() && (token.Length > 0 || Config()));
            Config();
            web = new WebView2 { Dock = DockStyle.Fill, Visible = false, DefaultBackgroundColor = BackColor, AllowExternalDrop = true };
            Controls.Add(web);
            var o = new CoreWebView2EnvironmentOptions("--disk-cache-size=31457280 --disable-background-networking --disable-component-update --disable-sync --disable-features=msSmartScreenProtection,msEdgeShoppingAssistant,Translate,OptimizationHints,msPdfOOUI --autoplay-policy=no-user-gesture-required", "ko");
            var env = await CoreWebView2Environment.CreateAsync(null, Path.Combine(root, "data", "webview"), o);
            await web.EnsureCoreWebView2Async(env);
            var c = web.CoreWebView2;
            c.Settings.AreDefaultContextMenusEnabled = false;
            c.Settings.IsStatusBarEnabled = false;
            c.Settings.IsZoomControlEnabled = false;
            c.Settings.AreBrowserAcceleratorKeysEnabled = false;
            c.Settings.IsPasswordAutosaveEnabled = false;
            c.Settings.IsGeneralAutofillEnabled = false;
            // (off would also keep two fingers on the touchpad from reaching the page, which zooms the note with them;
            //  main.js sees to it that they zoom nothing else)
            c.Settings.IsPinchZoomEnabled = true;
            c.Settings.IsSwipeNavigationEnabled = false;
            c.Settings.AreDevToolsEnabled = Environment.GetEnvironmentVariable("EULER_DEV") == "1";
            c.WebMessageReceived += (s, e) => Message_(e.WebMessageAsJson);
            c.PermissionRequested += (s, e) => { if (e.PermissionKind == CoreWebView2PermissionKind.ClipboardRead && e.Uri.StartsWith(Base)) e.State = CoreWebView2PermissionState.Allow; };
            c.NewWindowRequested += (s, e) => { e.Handled = true; Outside(e.Uri); };
            c.NavigationStarting += (s, e) => { if (!e.Uri.StartsWith(Base + "/") && e.Uri != "about:blank") { e.Cancel = true; Outside(e.Uri); } };
            c.ProcessFailed += (s, e) => { if (e.ProcessFailedKind == CoreWebView2ProcessFailedKind.RenderProcessExited) BeginInvoke((Action)(() => c.Reload())); };
            c.NavigationCompleted += (s, e) => { if (e.IsSuccess) Loaded(); };
            if (!await host) { Fail("오일러 노트를 시작하지 못했어요.\nlogs 폴더의 기록을 확인해 주세요."); return; }
            c.Navigate(Base + "/?k=" + Uri.EscapeDataString(token));
            watch.Start();
        }
        catch (WebView2RuntimeNotFoundException) { Fail("Microsoft Edge WebView2 런타임이 필요해요."); }
        catch (Exception e) { Fail("창을 열지 못했어요.\n" + e.Message); }
    }
    static void Outside(string uri) { if (uri.StartsWith("http")) try { Process.Start(new ProcessStartInfo(uri) { UseShellExecute = true }); } catch (Exception) { } }
    void Fail(string t) { say.Text = t; say.Visible = true; Center(); }

    async void Loaded()
    {
        if (!ready)
        {
            ready = true;
            for (int k = 0; k < 60; k++) { if (await web.ExecuteScriptAsync("!!window.euler") == "true") break; await Task.Delay(30); }
            web.Visible = true; web.BringToFront(); web.Focus();
            art.Visible = say.Visible = false;
        }
        Files();
    }
    void Files() { while (ready && files.Count > 0) web.ExecuteScriptAsync("window.euler&&euler.file(" + Quote(files.Dequeue()) + ")"); }
    static string Quote(string s) { var b = new StringBuilder("\""); foreach (var c in s) { if (c == '"' || c == '\\') b.Append('\\').Append(c); else if (c < 32) b.Append("\\u").Append(((int)c).ToString("x4")); else b.Append(c); } return b.Append('"').ToString(); }

    void Message_(string j)
    {
        var t = Regex.Match(j, "\"theme\":\"(\\w+)\"");
        if (t.Success) Caption(t.Groups[1].Value == "dark");
        if (j.Contains("\"keep\":")) { keep = j.Contains("\"keep\":true"); Tray(); }
        if (j.Contains("\"full\":")) Full(j.Contains("\"full\":true"));
    }
    void Full(bool on)
    {
        if (on == full) return;
        if (on) { wasState = WindowState; was = WindowState == FormWindowState.Normal ? Bounds : RestoreBounds; full = true; WindowState = FormWindowState.Normal; FormBorderStyle = FormBorderStyle.None; Bounds = Screen.FromControl(this).Bounds; }
        else { FormBorderStyle = FormBorderStyle.Sizable; Bounds = was; WindowState = wasState; full = false; Caption(dark); }
    }
    public void Come(string[] more)
    {
        foreach (var f in more) files.Enqueue(f);
        Show();
        if (WindowState == FormWindowState.Minimized) ShowWindow(Handle, 9);        // (back to the size it had)
        Activate(); SetForegroundWindow(Handle); Files();
    }

    /** The host is looked after while the window (or the sync in the background) is wanted. */
    void Watch()
    {
        beat++;
        bool hold = keep && beat % 6 == 0;
        Task.Run(() =>
        {
            if (Up()) { missed = 0; if (hold) try { Ask("/api/hold", true, 1500); } catch (Exception) { } }
            else if (!leaving && ++missed >= 2) { missed = 0; Host(); }
        });
    }
    void Tray()
    {
        if (!keep) { if (tray != null) { tray.Visible = false; tray.Dispose(); tray = null; } return; }
        if (tray != null) return;
        var m = new ContextMenuStrip();
        m.Items.Add("오일러 노트 열기", null, delegate { Come(new string[0]); });
        m.Items.Add("끝내기", null, delegate { leaving = true; Close(); });
        tray = new NotifyIcon { Icon = Icon, Text = "오일러 노트 (태블릿과 동기화 중)", ContextMenuStrip = m, Visible = true };
        tray.MouseClick += (s, e) => { if (e.Button == MouseButtons.Left) Come(new string[0]); };
    }
    void Closing_(object s, FormClosingEventArgs e)
    {
        Remember();
        if (keep && !leaving && e.CloseReason == CloseReason.UserClosing) { e.Cancel = true; if (full) Full(false); Hide(); return; }
        leaving = true; watch.Stop();
        if (tray != null) tray.Visible = false;
        Hide();
        // (what was written a moment ago is on its way: the page stores it before the host goes)
        try
        {
            for (int n = 0; n < 12; n++)
            {
                var t = web.ExecuteScriptAsync("window.euler?euler.bye():0");
                for (int k = 0; k < 30 && !t.IsCompleted; k++) { Application.DoEvents(); Thread.Sleep(10); }
                if (t.IsCompleted && t.Result == "0") break;
                Thread.Sleep(60);
            }
        }
        catch (Exception) { }
        try { Ask("/api/quit?soft=1", true, 1500); } catch (Exception) { }
    }
}
