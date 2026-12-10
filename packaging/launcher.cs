// 极简启动器：双击后找 Java、把 jar 拉起来，自己立刻退出。
//
// 为什么要有它：直接双击 jar 会用 javaw 打开但留下黑窗口，做成 exe 才能
// 有自己的图标、能放桌面快捷方式、并且完全没有控制台窗口。
//
// 编译方式见 pack-desktop.ps1（csc /target:winexe），产物约 15KB。
// 和之前用 jpackage 的版本相比：不再打包 150MB 的 Java 运行时，
// 体积从 176MB 降到 26MB，代价是这台机器上得装着 JDK 21。

using System;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;

static class Program
{
    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int MessageBoxW(IntPtr hWnd, string text, string caption, uint type);

    [STAThread]
    private static void Main()
    {
        string dir = AppDomain.CurrentDomain.BaseDirectory;
        string jar = Path.Combine(dir, "im-server.jar");

        if (!File.Exists(jar))
        {
            Error("找不到 im-server.jar。\n\nexe 必须和 jar 放在同一个目录里。");
            return;
        }

        string java = FindJava(dir);
        if (java == null)
        {
            Error("没有找到 Java 21。\n\n三种解决办法任选一种：\n"
                + "1. 装一个 JDK 21，然后重新运行 pack-desktop.ps1\n"
                + "2. 在本目录建一个 java-home.txt，里面只写 JDK 路径，例如：\n"
                + "   E:\\Java\\jdk-21.0.2+13\n"
                + "3. 把 javaw.exe 所在目录加进 PATH");
            return;
        }

        ProcessStartInfo psi = new ProcessStartInfo();
        psi.FileName = java;
        // -Dim.desktop=true 是"托盘模式"的开关，Java 那边看到它才会挂托盘、
        // 把日志写文件、并且做单实例检测
        psi.Arguments = "-Dim.desktop=true -jar \"" + jar + "\"";
        psi.WorkingDirectory = dir;   // application-local.yml 是按工作目录找的
        psi.UseShellExecute = false;
        psi.CreateNoWindow = true;

        try
        {
            Process.Start(psi);
        }
        catch (Exception e)
        {
            Error("启动 Java 失败：\n\n" + e.Message
                + "\n\n用的程序是：" + java);
        }
    }

    /// <summary>
    /// 按可信度从高到低找 javaw.exe。
    /// javaw 而不是 java：前者不带控制台窗口，正是我们要的效果。
    /// </summary>
    private static string FindJava(string dir)
    {
        // 1. 同目录的 java-home.txt，由打包脚本写入，优先级最高
        string txt = Path.Combine(dir, "java-home.txt");
        if (File.Exists(txt))
        {
            string hit = Exe(File.ReadAllText(txt).Trim());
            if (hit != null) return hit;
        }

        // 2. 环境变量 JAVA_HOME
        string jh = Environment.GetEnvironmentVariable("JAVA_HOME");
        if (!string.IsNullOrEmpty(jh))
        {
            string hit = Exe(jh);
            if (hit != null) return hit;
        }

        // 3. PATH 里任意一个 javaw.exe
        string path = Environment.GetEnvironmentVariable("PATH");
        if (!string.IsNullOrEmpty(path))
        {
            foreach (string seg in path.Split(';'))
            {
                string s = seg.Trim();
                if (s.Length == 0) continue;
                try
                {
                    string exe = Path.Combine(s, "javaw.exe");
                    if (File.Exists(exe)) return exe;
                }
                catch
                {
                    // PATH 里可能有非法字符段，跳过就好
                }
            }
        }

        // 4. 几个常见安装目录，版本号大的排前面
        string[] roots = {
            @"C:\Program Files\Java",
            @"C:\Program Files\Eclipse Adoptium",
            @"C:\Program Files\Microsoft\jdk",
            @"D:\Java",
            @"E:\Java"
        };
        foreach (string root in roots)
        {
            if (!Directory.Exists(root)) continue;
            string[] dirs = Directory.GetDirectories(root);
            Array.Sort(dirs);
            Array.Reverse(dirs);
            foreach (string d in dirs)
            {
                string hit = Exe(d);
                if (hit != null) return hit;
            }
        }

        return null;
    }

    private static string Exe(string home)
    {
        if (string.IsNullOrEmpty(home)) return null;
        try
        {
            string exe = Path.Combine(home, "bin", "javaw.exe");
            return File.Exists(exe) ? exe : null;
        }
        catch
        {
            return null;
        }
    }

    /// <summary>0x10 = MB_ICONERROR，弹出来带红叉，比静默失败强</summary>
    private static void Error(string msg)
    {
        MessageBoxW(IntPtr.Zero, msg, "IM 聊天服务", 0x10);
    }
}