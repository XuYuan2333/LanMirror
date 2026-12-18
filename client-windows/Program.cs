using System.Windows.Forms;

namespace LanMirrorClient;

internal static class Program
{
    [STAThread]
    private static void Main()
    {
        Application.SetUnhandledExceptionMode(UnhandledExceptionMode.CatchException);
        Application.ThreadException += (_, e) =>
        {
            MainForm.LogLine("UI exception: " + e.Exception);
            MessageBox.Show("程序遇到异常：" + e.Exception.Message +
                "\n\n日志：" + MainForm.LogPath, "LanMirror 轻客户端",
                MessageBoxButtons.OK, MessageBoxIcon.Error);
        };
        AppDomain.CurrentDomain.UnhandledException += (_, e) =>
        {
            MainForm.LogLine("Unhandled exception: " + e.ExceptionObject);
        };
        ApplicationConfiguration.Initialize();
        Application.Run(new MainForm());
    }
}
