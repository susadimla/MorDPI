using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Runtime.CompilerServices;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

namespace MorDPI
{
    // Bellek ayırmadan beklenebilen soket işlemi.
    sealed class Io : SocketAsyncEventArgs, INotifyCompletion
    {
        static readonly Action Finished = delegate { };
        Action next;
        bool sync;

        public Io GetAwaiter() { return this; }
        public bool IsCompleted { get { return sync; } }

        protected override void OnCompleted(SocketAsyncEventArgs e)
        {
            Action c = next ?? Interlocked.CompareExchange(ref next, Finished, null);
            if (c != null) c();
        }

        public void OnCompleted(Action c)
        {
            if (next == Finished || Interlocked.CompareExchange(ref next, c, null) == Finished) Task.Run(c);
        }

        public int GetResult()
        {
            if (SocketError != SocketError.Success) throw new SocketException((int)SocketError);
            return BytesTransferred;
        }

        public Io Receive(Socket s, byte[] b, int at, int count)
        {
            next = null;
            SetBuffer(b, at, count);
            sync = !s.ReceiveAsync(this);
            return this;
        }

        public Io Send(Socket s, byte[] b, int at, int count)
        {
            next = null;
            SetBuffer(b, at, count);
            sync = !s.SendAsync(this);
            return this;
        }
    }

    static class Pool
    {
        public const int Size = 32 * 1024;
        static readonly ConcurrentBag<byte[]> bag = new ConcurrentBag<byte[]>();
        public static byte[] Take() { byte[] b; return bag.TryTake(out b) ? b : new byte[Size]; }
        public static void Give(byte[] b) { if (bag.Count < 256) bag.Add(b); }
    }

    static class Net
    {
        public static void Close(Socket s) { if (s != null) try { s.Close(); } catch { } }

        public static void CloseWhenReady(Task<Socket> t)
        {
            t.ContinueWith(x => { if (x.Status == TaskStatus.RanToCompletion) Close(x.Result); else { var ignored = x.Exception; } });
        }

        static async Task<Socket> Connect(IPAddress ip, int port)
        {
            var s = new Socket(ip.AddressFamily, SocketType.Stream, ProtocolType.Tcp);
            try
            {
                s.NoDelay = true;
                s.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.KeepAlive, true);
                await Task.Factory.FromAsync((done, x) => s.BeginConnect(ip, port, done, x), s.EndConnect, null).ConfigureAwait(false);
                return s;
            }
            catch { Close(s); throw; }
        }

        // Adresleri 250 ms arayla dener, ilk bağlanan kazanır.
        public static async Task<Socket> Dial(string host, int port)
        {
            IPAddress[] ips = await Doh.Resolve(host).ConfigureAwait(false);
            var live = new List<Task<Socket>>();
            int next = 0, max = Math.Min(ips.Length, 4);
            Exception last = new SocketException((int)SocketError.HostNotFound);
            while (true)
            {
                if (next < max) live.Add(Connect(ips[next++], port));
                if (live.Count == 0) throw last;
                Task timer = Task.Delay(next < max ? 250 : 8000);
                var wait = new List<Task>(live);
                wait.Add(timer);
                Task done = await Task.WhenAny(wait).ConfigureAwait(false);
                if (done == timer)
                {
                    if (next < max) continue;
                    foreach (var t in live) CloseWhenReady(t);
                    throw new SocketException((int)SocketError.TimedOut);
                }
                var c = (Task<Socket>)done;
                live.Remove(c);
                if (c.Status == TaskStatus.RanToCompletion)
                {
                    foreach (var t in live) CloseWhenReady(t);
                    return c.Result;
                }
                last = c.Exception.InnerException;
            }
        }
    }

    // Yalnızca 127.0.0.1'i dinleyen yerel vekil.
    sealed class Engine
    {
        public const int PreferredPort = 18018;

        readonly ConcurrentDictionary<Session, byte> sessions = new ConcurrentDictionary<Session, byte>();
        Socket listener;
        long bytes;
        int active;

        public int Port { get; private set; }
        public int ProbePort;               // gecikme ölçümü; sayaçlara katılmaz
        public bool Running { get { return listener != null; } }
        public long Bytes { get { return Interlocked.Read(ref bytes); } }
        public int Active { get { return Volatile.Read(ref active); } }

        public void Start()
        {
            if (listener != null) return;
            Socket s = null;
            foreach (int port in new[] { PreferredPort, 0 })
            {
                s = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
                try
                {
                    s.ExclusiveAddressUse = true;
                    s.Bind(new IPEndPoint(IPAddress.Loopback, port));
                    s.Listen(512);
                    break;
                }
                catch (SocketException) { Net.Close(s); if (port == 0) throw; }
            }
            Port = ((IPEndPoint)s.LocalEndPoint).Port;
            Interlocked.Exchange(ref bytes, 0);
            listener = s;
            Doh.Warm();
            Accept(s);
        }

        public void Stop()
        {
            Socket s = listener;
            listener = null;
            Net.Close(s);
            foreach (Session x in sessions.Keys) x.Close();
        }

        async void Accept(Socket s)
        {
            while (listener == s)
            {
                Socket c;
                try { c = await Task.Factory.FromAsync<Socket>(s.BeginAccept, s.EndAccept, null).ConfigureAwait(false); }
                catch (ObjectDisposedException) { return; }
                catch (SocketException) { if (listener != s) return; continue; }
                c.NoDelay = true;
                var x = new Session(this, c);
                sessions[x] = 0;
                Task ignored = Task.Run(() => x.Run());
            }
        }

        internal void Opened() { Interlocked.Increment(ref active); }
        internal void Count(int n) { Interlocked.Add(ref bytes, n); }
        internal void Ended(Session x, bool counted)
        {
            byte b;
            sessions.TryRemove(x, out b);
            if (counted) Interlocked.Decrement(ref active);
        }
    }

    sealed class Session
    {
        static readonly byte[] Established = Encoding.ASCII.GetBytes("HTTP/1.1 200 Connection established\r\n\r\n");
        static readonly byte[] BadRequest = Encoding.ASCII.GetBytes("HTTP/1.1 400 Bad Request\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");
        static readonly byte[] BadGateway = Encoding.ASCII.GetBytes("HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");
        static readonly Encoding Latin = Encoding.GetEncoding(28591);

        readonly Engine engine;
        readonly Socket client;
        Socket server;
        bool closed, counted;

        public Session(Engine e, Socket c) { engine = e; client = c; }

        public void Close() { closed = true; Net.Close(client); Net.Close(server); }

        public async Task Run()
        {
            byte[] buf = Pool.Take();
            var io = new Io();
            try
            {
                int have = 0, end = -1;
                Task late = Task.Delay(15000);
                Task guard = late.ContinueWith(t => { if (end < 0) Close(); });
                while (end < 0)
                {
                    if (have == buf.Length) { client.Send(BadRequest); return; }
                    int n = await io.Receive(client, buf, have, buf.Length - have);
                    if (n == 0) return;
                    end = HeadEnd(buf, Math.Max(0, have - 3), have + n);
                    have += n;
                }

                string head = Latin.GetString(buf, 0, end);
                int eol = head.IndexOf("\r\n", StringComparison.Ordinal);
                string[] first = head.Substring(0, eol).Split(' ');
                if (first.Length != 3) { client.Send(BadRequest); return; }

                string host; int port;
                if (first[0] == "CONNECT")
                {
                    if (!Target(first[1], 443, out host, out port) || Self(host, port)) { client.Send(BadRequest); return; }
                    CountIn(host, port);
                    await Tunnel(io, buf, end, have, host, port);
                }
                else
                {
                    Uri u;
                    if (!Uri.TryCreate(first[1], UriKind.Absolute, out u) || u.Scheme != "http" || Self(u.DnsSafeHost, u.Port)) { client.Send(BadRequest); return; }
                    CountIn(u.DnsSafeHost, u.Port);
                    await PlainHttp(buf, end, have, head.Substring(eol + 2), first, u);
                }
            }
            catch (Exception) { /* bağlantı koptu; aşağıda kapanır */ }
            finally
            {
                Close();
                io.Dispose();
                Pool.Give(buf);
                engine.Ended(this, counted);
            }
        }

        void CountIn(string host, int port)
        {
            if (port == engine.ProbePort && host == "127.0.0.1") return;
            counted = true;
            engine.Opened();
        }

        bool Self(string host, int port)
        {
            IPAddress ip;
            return port == engine.Port && (host == "localhost" || (IPAddress.TryParse(host, out ip) && IPAddress.IsLoopback(ip)));
        }

        async Task Tunnel(Io io, byte[] buf, int start, int have, string host, int port)
        {
            // Hedefe bağlanma ile tarayıcının ilk paketini bekleme aynı anda yürür.
            Task<Socket> dial = Net.Dial(host, port);
            bool used = false;
            try
            {
                client.Send(Established);
                Buffer.BlockCopy(buf, start, buf, 0, have - start);
                Task<int> opening = Opening(io, buf, have - start);
                await Task.WhenAny(opening, Task.Delay(port == 443 ? 5000 : 700)).ConfigureAwait(false);

                if (!opening.IsCompleted)
                {
                    // Önce sunucunun konuştuğu protokoller
                    server = await dial.ConfigureAwait(false); used = true;
                    Task down = Pump(server, client);
                    int late = await opening.ConfigureAwait(false);
                    if (late > 0) server.Send(buf, 0, late, SocketFlags.None);
                    await Finish(late > 0 ? Pump(client, server) : Task.FromResult(0), down).ConfigureAwait(false);
                    return;
                }

                int n = await opening.ConfigureAwait(false);
                if (n == 0) return;
                engine.Count(n);

                if (buf[0] != 0x16)
                {
                    server = await dial.ConfigureAwait(false); used = true;
                    server.Send(buf, 0, n, SocketFlags.None);
                    await Finish(Pump(client, server), Pump(server, client)).ConfigureAwait(false);
                    return;
                }

                var hello = new byte[n];
                Buffer.BlockCopy(buf, 0, hello, 0, n);
                used = true;
                Attempt win = await Race(host, port, hello, dial).ConfigureAwait(false);
                if (win == null) return;
                server = win.Socket;
                if (closed) return;
                Task up = Pump(client, server);
                engine.Count(win.Length);
                client.Send(win.Data, 0, win.Length, SocketFlags.None);
                Pool.Give(win.Data);
                await Finish(up, Pump(server, client)).ConfigureAwait(false);
            }
            finally { if (!used) Net.CloseWhenReady(dial); }
        }

        // TLS ise ilk kaydın tamamını, değilse ilk gelen veriyi okur.
        async Task<int> Opening(Io io, byte[] buf, int have)
        {
            while (true)
            {
                if (have > 0 && buf[0] != 0x16) return have;
                if (have >= 5)
                {
                    int need = 5 + ((buf[3] << 8) | buf[4]);
                    if (have >= need || need > buf.Length) return have;
                }
                int n = await io.Receive(client, buf, have, buf.Length - have);
                if (n == 0) return have;
                have += n;
            }
        }

        // Bir yöntemi dener; yanıt gecikirse beklemeden sıradakini de başlatır, ilk geçerli yanıt kazanır.
        static async Task<Attempt> Race(string host, int port, byte[] hello, Task<Socket> dial)
        {
            bool known;
            int[] order = Learned.Order(host, out known);
            var live = new List<Attempt>();
            var clock = Stopwatch.StartNew();
            try { await dial.ConfigureAwait(false); } catch { return null; }
            int rtt = (int)Math.Min(clock.ElapsedMilliseconds, 300);
            int patience = (known ? 600 : 200) + 3 * rtt;

            for (int i = 0; i < order.Length; i++)
            {
                live.Add(new Attempt(order[i], i == 0 ? dial : Net.Dial(host, port), hello));
                bool last = i == order.Length - 1;
                Task timer = Task.Delay(last ? 6000 : patience);
                while (live.Count > 0)
                {
                    var wait = new List<Task>();
                    foreach (Attempt a in live) wait.Add(a.Done);
                    wait.Add(timer);
                    Task done = await Task.WhenAny(wait).ConfigureAwait(false);
                    if (done == timer) break;
                    Attempt hit = live.Find(a => a.Done == done);
                    live.Remove(hit);
                    if (hit.Ok) { Settle(host, hit, live); return hit; }
                    if (!last) break;           // reddedildi: beklemeden sıradaki yöntem
                }
            }
            foreach (Attempt a in live) a.Abort();
            Learned.Forget(host);
            return null;
        }

        // Düz bağlantı yalnızca yavaş kalmışsa site "engelli" sayılmasın.
        static async void Settle(string host, Attempt win, List<Attempt> rest)
        {
            Learned.Remember(host, win.Method);
            Attempt plain = rest.Find(a => a.Method == Bypass.Plain);
            foreach (Attempt a in rest) if (a != plain) a.Abort();
            if (plain == null) return;
            await Task.WhenAny(plain.Done, Task.Delay(3000)).ConfigureAwait(false);
            if (plain.Done.IsCompleted && plain.Ok) Learned.Remember(host, Bypass.Plain);
            plain.Abort();
        }

        async Task PlainHttp(byte[] buf, int end, int have, string headers, string[] first, Uri u)
        {
            Socket s = null;
            try { s = await Net.Dial(u.DnsSafeHost, u.Port).ConfigureAwait(false); } catch { }
            if (s == null) { client.Send(BadGateway); return; }
            server = s;

            bool upgrade = headers.IndexOf("\nUpgrade:", StringComparison.OrdinalIgnoreCase) >= 0 || headers.StartsWith("Upgrade:", StringComparison.OrdinalIgnoreCase);
            var o = new StringBuilder(first[0] + " " + u.PathAndQuery + " " + first[2] + "\r\n");
            int cut = -1;
            foreach (string line in headers.Split(new[] { "\r\n" }, StringSplitOptions.RemoveEmptyEntries))
            {
                if (line.StartsWith("Proxy-", StringComparison.OrdinalIgnoreCase)) continue;
                if (!upgrade && line.StartsWith("Connection:", StringComparison.OrdinalIgnoreCase)) continue;
                if (cut < 0 && line.StartsWith("Host:", StringComparison.OrdinalIgnoreCase)) cut = o.Length + 5 + (line.Length - 5) / 2;
                o.Append(line).Append("\r\n");
            }
            if (!upgrade) o.Append("Connection: close\r\n");
            o.Append("\r\n");
            byte[] d = Latin.GetBytes(o.ToString());
            if (cut < 0) cut = 1;
            server.Send(d, 0, cut, SocketFlags.None);
            server.Send(d, cut, d.Length - cut, SocketFlags.None);
            if (have > end) server.Send(buf, end, have - end, SocketFlags.None);
            engine.Count(have);
            await Finish(Pump(client, server), Pump(server, client)).ConfigureAwait(false);
        }

        static async Task Finish(Task up, Task down)
        {
            await Task.WhenAny(up, down).ConfigureAwait(false);
            using (var stop = new CancellationTokenSource())
            {
                await Task.WhenAny(Task.WhenAll(up, down), Task.Delay(5 * 60 * 1000, stop.Token)).ConfigureAwait(false);
                stop.Cancel();
            }
        }

        async Task Pump(Socket from, Socket to)
        {
            byte[] buf = Pool.Take();
            var io = new Io();
            try
            {
                while (true)
                {
                    int n = await io.Receive(from, buf, 0, buf.Length);
                    if (n == 0) break;
                    if (counted) engine.Count(n);
                    for (int at = 0; at < n;) at += await io.Send(to, buf, at, n - at);
                }
                to.Shutdown(SocketShutdown.Send);
            }
            catch (Exception) { Close(); }
            finally { io.Dispose(); Pool.Give(buf); }
        }

        static int HeadEnd(byte[] b, int from, int to)
        {
            for (int i = from; i + 3 < to; i++)
                if (b[i] == 13 && b[i + 1] == 10 && b[i + 2] == 13 && b[i + 3] == 10) return i + 4;
            return -1;
        }

        static bool Target(string s, int fallback, out string host, out int port)
        {
            host = s; port = fallback;
            int c = s.LastIndexOf(':');
            if (c > s.LastIndexOf(']'))
            {
                if (!int.TryParse(s.Substring(c + 1), out port) || port < 1 || port > 65535) return false;
                host = s.Substring(0, c);
            }
            host = host.Trim('[', ']');
            return host.Length > 0;
        }
    }

    sealed class Attempt
    {
        public readonly int Method;
        public readonly Task Done;
        public Socket Socket;
        public byte[] Data;
        public int Length;
        public bool Ok;
        volatile bool dead;

        public Attempt(int method, Task<Socket> dial, byte[] hello)
        {
            Method = method;
            Done = Run(dial, hello);
        }

        public void Abort() { dead = true; Net.Close(Socket); }

        async Task Run(Task<Socket> dial, byte[] hello)
        {
            byte[] buf = Pool.Take();
            var io = new Io();
            try
            {
                Socket = await dial.ConfigureAwait(false);
                if (dead) return;
                Bypass.Send(Socket, hello, Method);
                int n = await io.Receive(Socket, buf, 0, buf.Length);
                // 0x16: el sıkışma. 0x15 (uyarı) yalnızca düz bağlantıda sunucunun gerçek yanıtı sayılır.
                if (n > 0 && (buf[0] == 0x16 || (buf[0] == 0x15 && Method == Bypass.Plain))) { Data = buf; Length = n; Ok = true; }
            }
            catch (Exception) { }
            finally
            {
                io.Dispose();
                if (!Ok) { Net.Close(Socket); Pool.Give(buf); }
            }
        }
    }
}
