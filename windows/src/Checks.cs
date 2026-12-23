using System;
using System.Diagnostics;
using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Threading.Tasks;

namespace MorDPI
{
    // Programın eklediği gecikmeyi gerçek gidiş-dönüşle ölçer:
    // küçük paketler vekilin içinden geçip bilgisayardaki bir yankı noktasından geri döner.
    sealed class LatencyProbe
    {
        Socket echo, line;

        public void Start(Engine engine)
        {
            Stop();
            echo = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
            echo.Bind(new IPEndPoint(IPAddress.Loopback, 0));
            echo.Listen(1);
            int port = ((IPEndPoint)echo.LocalEndPoint).Port;
            engine.ProbePort = port;
            Socket e = echo;
            Task.Run(() =>
            {
                try
                {
                    using (Socket s = e.Accept())
                    {
                        s.NoDelay = true;
                        var b = new byte[64];
                        int n;
                        while ((n = s.Receive(b)) > 0) s.Send(b, n, SocketFlags.None);
                    }
                }
                catch (SocketException) { }
                catch (ObjectDisposedException) { }
            });
            line = SiteCheck.OpenTunnel(engine.Port, "127.0.0.1", port);
        }

        // 9 gidiş-dönüşün ortancası (ms)
        public double Measure()
        {
            var ms = new double[9];
            var b = new byte[16];
            line.ReceiveTimeout = 2000;
            for (int i = 0; i < ms.Length; i++)
            {
                long t = Stopwatch.GetTimestamp();
                line.Send(b, 16, SocketFlags.None);
                for (int got = 0; got < 16;)
                {
                    int n = line.Receive(b, got, 16 - got, SocketFlags.None);
                    if (n == 0) throw new SocketException((int)SocketError.ConnectionReset);
                    got += n;
                }
                ms[i] = (Stopwatch.GetTimestamp() - t) * 1000.0 / Stopwatch.Frequency;
            }
            Array.Sort(ms);
            return ms[ms.Length / 2];
        }

        public void Stop() { Net.Close(line); Net.Close(echo); line = echo = null; }
    }

    enum SiteState { Opens, NoReply, Redirected }

    struct SiteResult { public SiteState State; public int Ms; }

    static class SiteCheck
    {
        public static Socket OpenTunnel(int proxyPort, string host, int port)
        {
            var s = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
            try
            {
                s.NoDelay = true;
                s.ReceiveTimeout = 5000;
                s.Connect(IPAddress.Loopback, proxyPort);
                s.Send(Encoding.ASCII.GetBytes("CONNECT " + host + ":" + port + " HTTP/1.1\r\n\r\n"));
                var one = new byte[1];
                for (int matched = 0; matched < 4;)
                {
                    if (s.Receive(one) == 0) throw new SocketException((int)SocketError.ConnectionReset);
                    byte want = (byte)(matched % 2 == 0 ? 13 : 10);
                    matched = one[0] == want ? matched + 1 : (one[0] == 13 ? 1 : 0);
                }
                return s;
            }
            catch { Net.Close(s); throw; }
        }

        // proxyPort 0 ise programı atlayıp doğrudan dener.
        public static Task<SiteResult> Run(string host, int proxyPort)
        {
            return Task.Run(() =>
            {
                var r = new SiteResult { State = SiteState.NoReply };
                var clock = Stopwatch.StartNew();
                Socket s = null;
                bool wrongName = false;
                try
                {
                    if (proxyPort != 0) s = OpenTunnel(proxyPort, host, 443);
                    else
                    {
                        s = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
                        IAsyncResult c = s.BeginConnect(host, 443, null, null);
                        if (!c.AsyncWaitHandle.WaitOne(5000)) return r;
                        s.EndConnect(c);
                    }
                    s.ReceiveTimeout = s.SendTimeout = 7000;
                    RemoteCertificateValidationCallback check = (o, cert, chain, errors) =>
                    {
                        wrongName = (errors & SslPolicyErrors.RemoteCertificateNameMismatch) != 0;
                        return errors == SslPolicyErrors.None;
                    };
                    using (var tls = new SslStream(new NetworkStream(s, true), false, check))
                    {
                        tls.AuthenticateAsClient(host, null, SslProtocols.None, false);
                        r.State = SiteState.Opens;
                        r.Ms = (int)clock.ElapsedMilliseconds;
                    }
                }
                catch (Exception) { if (wrongName) r.State = SiteState.Redirected; }
                finally { Net.Close(s); }
                return r;
            });
        }
    }
}
