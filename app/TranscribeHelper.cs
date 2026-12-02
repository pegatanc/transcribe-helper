// Transcribe Helper: Windows tray app that runs server.js and holds its settings.
// Build: app\build.cmd (uses the C# compiler that ships with Windows; C# 5 syntax only).
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.Linq;
using System.Net.NetworkInformation;
using System.Text;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

static class App
{
    const int Port = 8443;
    const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
    const string RunName = "Transcribe Helper";

    static readonly string Root = AppDomain.CurrentDomain.BaseDirectory.TrimEnd('\\'); // exe lives next to server.js
    static readonly string EnvFile = Path.Combine(Root, ".env");
    static readonly string LogFile = Path.Combine(Root, "server.log");

    public static readonly string[][] Models = {
        new[] { "jev-1.13-free", "Jev free (no key needed)" },
        new[] { "jev-latest", "Jev (needs TypeSafe key)" },
        new[] { "claude-opus-5-5", "Claude Opus (needs Anthropic key)" },
    };

    static NotifyIcon tray;
    static Icon iconOn, iconOff;
    static Process proc;
    static bool wantRunning;
    static readonly List<DateTime> restarts = new List<DateTime>();
    static ToolStripMenuItem miStart, miStop;

    [STAThread]
    static void Main()
    {
        bool fresh;
        using (new Mutex(true, @"Local\TranscribeHelperTray", out fresh))
        {
            if (!fresh) return; // already running
            Application.EnableVisualStyles();
            iconOn = MakeIcon(Color.FromArgb(46, 160, 67));
            iconOff = MakeIcon(Color.FromArgb(130, 130, 130));

            var menu = new ContextMenuStrip();
            var open = Item(menu, "Open display page", delegate { OpenUrl(BaseUrl()); });
            open.Font = new Font(open.Font, FontStyle.Bold);
            Item(menu, "Copy phone link", delegate { Clipboard.SetText(BaseUrl() + "phone"); Balloon("Phone link copied."); });
            menu.Items.Add(new ToolStripSeparator());
            miStart = Item(menu, "Start server", delegate { StartServer(); });
            miStop = Item(menu, "Stop server", delegate { StopServer(); });
            Item(menu, "Restart server", delegate { RestartServer(); });
            menu.Items.Add(new ToolStripSeparator());
            Item(menu, "Settings…", delegate { ShowSettings(); }); // escaped: old csc reads BOM-less files as ANSI
            Item(menu, "Open log", delegate { if (!File.Exists(LogFile)) File.WriteAllText(LogFile, ""); Process.Start("notepad.exe", "\"" + LogFile + "\""); });
            menu.Items.Add(new ToolStripSeparator());
            Item(menu, "Quit", delegate { StopServer(); tray.Visible = false; Application.Exit(); });

            tray = new NotifyIcon { Icon = iconOff, ContextMenuStrip = menu, Visible = true };
            tray.DoubleClick += delegate { OpenUrl(BaseUrl()); };

            var timer = new System.Windows.Forms.Timer { Interval = 2000 };
            timer.Tick += delegate { Watch(); };
            timer.Start();

            StartServer();
            try { Application.Run(); }
            finally { StopServer(); tray.Visible = false; tray.Dispose(); }
        }
    }

    static ToolStripMenuItem Item(ContextMenuStrip m, string text, EventHandler click)
    {
        var i = new ToolStripMenuItem(text);
        i.Click += click;
        m.Items.Add(i);
        return i;
    }

    internal static Icon MakeIcon(Color c)
    {
        var bmp = new Bitmap(32, 32);
        using (var g = Graphics.FromImage(bmp))
        using (var path = new GraphicsPath())
        using (var font = new Font("Segoe UI", 17, FontStyle.Bold, GraphicsUnit.Pixel))
        using (var sf = new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center })
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.TextRenderingHint = System.Drawing.Text.TextRenderingHint.AntiAliasGridFit; // grey AA: ClearType fringes colour on a transparent icon
            const int d = 16;
            path.AddArc(1, 1, d, d, 180, 90); path.AddArc(31 - d, 1, d, d, 270, 90);
            path.AddArc(31 - d, 31 - d, d, d, 0, 90); path.AddArc(1, 31 - d, d, d, 90, 90);
            path.CloseFigure();
            using (var b = new SolidBrush(c)) g.FillPath(b, path);
            g.DrawString("T", font, Brushes.White, new RectangleF(0, 1, 32, 32), sf);
        }
        return Icon.FromHandle(bmp.GetHicon()); // two icons for the app's lifetime; no cleanup needed
    }

    static void Balloon(string text) { tray.ShowBalloonTip(4000, "Transcribe Helper", text, ToolTipIcon.Info); }

    static bool Running { get { return proc != null && !proc.HasExited; } }

    static void UpdateState()
    {
        bool run = Running;
        tray.Icon = run ? iconOn : iconOff;
        string t = "Transcribe Helper: " + (run ? "running" : "stopped") + " (" + CurrentModel() + ")";
        tray.Text = t.Length > 63 ? t.Substring(0, 63) : t; // NotifyIcon limit
        miStart.Enabled = !run;
        miStop.Enabled = run;
    }

    // ---- server process ----
    static bool PortInUse()
    {
        return IPGlobalProperties.GetIPGlobalProperties().GetActiveTcpListeners().Any(e => e.Port == Port);
    }

    static string FindNode()
    {
        foreach (var dir in (Environment.GetEnvironmentVariable("PATH") ?? "").Split(';'))
        {
            try { var p = Path.Combine(dir.Trim().Trim('"'), "node.exe"); if (File.Exists(p)) return p; } catch { }
        }
        return null;
    }

    static void StartServer()
    {
        if (Running) return;
        if (PortInUse()) { wantRunning = false; Balloon("Port " + Port + " is already in use. Is another copy running?"); UpdateState(); return; }
        string node = FindNode();
        if (node == null) { Balloon("node.exe not found. Install Node.js."); UpdateState(); return; }
        // cmd does the log redirection so the app never has to pump the server's output.
        var psi = new ProcessStartInfo(Environment.GetEnvironmentVariable("ComSpec") ?? "cmd.exe",
            "/d /c \"\"" + node + "\" server.js >> \"" + LogFile + "\" 2>&1\"")
        { WorkingDirectory = Root, UseShellExecute = false, CreateNoWindow = true };
        proc = Process.Start(psi);
        wantRunning = true;
        UpdateState();
    }

    static void StopServer()
    {
        wantRunning = false;
        if (proc != null)
        {
            try
            {
                if (!proc.HasExited)
                {
                    // /T also ends node.exe, the child of cmd.
                    var k = Process.Start(new ProcessStartInfo("taskkill.exe", "/T /F /PID " + proc.Id) { CreateNoWindow = true, UseShellExecute = false });
                    k.WaitForExit(3000);
                }
            }
            catch { }
            proc = null;
        }
        if (tray != null) UpdateState();
    }

    static void RestartServer()
    {
        StopServer();
        // node can hold the port for a moment after it is killed.
        for (int i = 0; i < 20 && PortInUse(); i++) Thread.Sleep(200);
        StartServer();
    }

    // Restart after a crash, but give up after 5 crashes in 5 minutes.
    static void Watch()
    {
        if (wantRunning && proc != null && proc.HasExited)
        {
            proc = null;
            restarts.RemoveAll(t => (DateTime.Now - t).TotalMinutes > 5);
            if (restarts.Count >= 5) { wantRunning = false; Balloon("The server keeps crashing, so it was stopped. See Open log."); }
            else { restarts.Add(DateTime.Now); StartServer(); }
        }
        UpdateState();
    }

    // ---- helpers ----
    static string BaseUrl()
    {
        try
        {
            var p = Process.Start(new ProcessStartInfo(@"C:\Program Files\Tailscale\tailscale.exe", "serve status")
            { UseShellExecute = false, RedirectStandardOutput = true, CreateNoWindow = true });
            string output = p.StandardOutput.ReadToEnd();
            p.WaitForExit(3000);
            foreach (var line in output.Split('\n'))
                if (line.StartsWith("https://")) return line.Split(' ')[0].Trim().TrimEnd('/') + "/";
        }
        catch { }
        return "https://localhost:" + Port + "/";
    }

    static void OpenUrl(string url) { Process.Start(new ProcessStartInfo(url) { UseShellExecute = true }); }

    public static string GetEnv(string name)
    {
        if (!File.Exists(EnvFile)) return null;
        foreach (var l in File.ReadAllLines(EnvFile))
        {
            int eq = l.IndexOf('=');
            if (eq > 0 && l.Substring(0, eq).Trim() == name) return l.Substring(eq + 1).Trim().Trim('"', '\'');
        }
        return null;
    }

    // Set or remove (value null/empty) one KEY=value line, keeping the others.
    public static void SetEnv(string name, string value)
    {
        var lines = File.Exists(EnvFile) ? File.ReadAllLines(EnvFile).ToList() : new List<string>();
        lines.RemoveAll(l => { int eq = l.IndexOf('='); return eq > 0 && l.Substring(0, eq).Trim() == name; });
        if (!string.IsNullOrEmpty(value)) lines.Add(name + "=" + value);
        File.WriteAllLines(EnvFile, lines, new UTF8Encoding(false));
    }

    public static string CurrentModel()
    {
        var m = GetEnv("MODEL");
        if (!string.IsNullOrEmpty(m)) return m;
        return string.IsNullOrEmpty(GetEnv("TYPESAFE_API_KEY")) ? "jev-1.13-free" : "jev-latest";
    }

    public static bool StartsWithWindows
    {
        get { using (var k = Registry.CurrentUser.OpenSubKey(RunKey)) return k != null && k.GetValue(RunName) != null; }
        set
        {
            using (var k = Registry.CurrentUser.CreateSubKey(RunKey))
                if (value) k.SetValue(RunName, "\"" + Application.ExecutablePath + "\"");
                else k.DeleteValue(RunName, false);
        }
    }

    static void ShowSettings()
    {
        using (var f = new SettingsForm())
            if (f.ShowDialog() == DialogResult.OK && f.ServerNeedsRestart) RestartServer();
        UpdateState();
    }
}

class SettingsForm : Form
{
    public bool ServerNeedsRestart;
    readonly ComboBox model = new ComboBox { DropDownStyle = ComboBoxStyle.DropDownList, Width = 300 };
    readonly TextBox typesafe = new TextBox { UseSystemPasswordChar = true, Width = 300 };
    readonly TextBox anthropic = new TextBox { UseSystemPasswordChar = true, Width = 300 };
    readonly CheckBox clearTypesafe = new CheckBox { Text = "Remove saved key", AutoSize = true };
    readonly CheckBox clearAnthropic = new CheckBox { Text = "Remove saved key", AutoSize = true };
    readonly CheckBox autostart = new CheckBox { Text = "Start with Windows", AutoSize = true };

    public SettingsForm()
    {
        Text = "Transcribe Helper settings";
        FormBorderStyle = FormBorderStyle.FixedDialog;
        MaximizeBox = MinimizeBox = false;
        StartPosition = FormStartPosition.CenterScreen;
        AutoSize = true; AutoSizeMode = AutoSizeMode.GrowAndShrink;
        Padding = new Padding(12);
        Font = new Font("Segoe UI", 9.5f);

        var grid = new TableLayoutPanel { ColumnCount = 2, AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink };
        foreach (var m in App.Models) model.Items.Add(m[1]);
        string cur = App.CurrentModel();
        model.SelectedIndex = Math.Max(0, Array.FindIndex(App.Models, m => m[0] == cur));

        Row(grid, "Model", model);
        Row(grid, "TypeSafe key", typesafe);
        Row(grid, "", Saved("TYPESAFE_API_KEY", clearTypesafe));
        Row(grid, "Anthropic key", anthropic);
        Row(grid, "", Saved("ANTHROPIC_API_KEY", clearAnthropic));
        autostart.Checked = App.StartsWithWindows;
        Row(grid, "", autostart);

        var ok = new Button { Text = "Save", DialogResult = DialogResult.OK, AutoSize = true };
        var cancel = new Button { Text = "Cancel", DialogResult = DialogResult.Cancel, AutoSize = true };
        var buttons = new FlowLayoutPanel { FlowDirection = FlowDirection.RightToLeft, AutoSize = true, Dock = DockStyle.Fill };
        buttons.Controls.Add(cancel); buttons.Controls.Add(ok);
        Row(grid, "", buttons);
        Controls.Add(grid);
        AcceptButton = ok; CancelButton = cancel;
        ok.Click += delegate { Save(); };
    }

    static void Row(TableLayoutPanel g, string label, Control c)
    {
        g.Controls.Add(new Label { Text = label, AutoSize = true, Anchor = AnchorStyles.Left, Margin = new Padding(0, 8, 12, 4) });
        g.Controls.Add(c);
    }

    // Under a key box: "saved" status plus a remove checkbox. Saved keys are never shown.
    static Control Saved(string env, CheckBox clear)
    {
        bool has = !string.IsNullOrEmpty(App.GetEnv(env));
        var p = new FlowLayoutPanel { AutoSize = true, Margin = new Padding(0) };
        p.Controls.Add(new Label { Text = has ? "A key is saved. Type a new one to replace it." : "No key saved.", AutoSize = true, ForeColor = Color.DimGray, Margin = new Padding(0, 4, 8, 0) });
        clear.Visible = has;
        p.Controls.Add(clear);
        return p;
    }

    void Save()
    {
        string newModel = App.Models[model.SelectedIndex][0];
        if (newModel != App.CurrentModel()) { App.SetEnv("MODEL", newModel); ServerNeedsRestart = true; }
        ServerNeedsRestart |= SaveKey("TYPESAFE_API_KEY", typesafe, clearTypesafe);
        ServerNeedsRestart |= SaveKey("ANTHROPIC_API_KEY", anthropic, clearAnthropic);
        if (autostart.Checked != App.StartsWithWindows) App.StartsWithWindows = autostart.Checked;
    }

    static bool SaveKey(string env, TextBox box, CheckBox clear)
    {
        string v = box.Text.Trim();
        if (v.Length > 0) { App.SetEnv(env, v); return true; }
        if (clear.Checked) { App.SetEnv(env, null); return true; }
        return false;
    }
}
