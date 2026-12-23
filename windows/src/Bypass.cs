using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Net.Sockets;

namespace MorDPI
{
    // TLS'in ilk paketini (ClientHello) denetim cihazının okuyamayacağı,
    // sunucunun ise sorunsuz birleştirdiği biçimlerde gönderir.
    static class Bypass
    {
        public const int Plain = 0;     // olduğu gibi
        public const int OobFirst = 1;  // ilk bayttan sonra araya acil (OOB) bayt koyarak
        public const int TlsRec = 2;    // iki ayrı TLS kaydına bölerek
        public const int OobMid = 3;    // aynısı, site adının ortasında
        public const int Disorder = 4;  // parçaları ters sırada ulaştırarak
        public const int Split = 5;     // düz TCP bölmesi
        public const int Count = 6;

        public static void Send(Socket s, byte[] d, int method)
        {
            int cut = method == Plain ? 0 : CutPoint(d);
            switch (method)
            {
                case OobMid: SendOob(s, d, cut); break;
                case OobFirst: SendOob(s, d, 1); break;
                case TlsRec: SendRecords(s, d, cut); break;
                case Disorder:
                    short ttl = s.Ttl;
                    s.Ttl = 1;
                    s.Send(d, 0, 1, SocketFlags.None);
                    s.Ttl = ttl;
                    s.Send(d, 1, d.Length - 1, SocketFlags.None);
                    break;
                case Split:
                    s.Send(d, 0, 1, SocketFlags.None);
                    s.Send(d, 1, cut - 1, SocketFlags.None);
                    s.Send(d, cut, d.Length - cut, SocketFlags.None);
                    break;
                default: s.Send(d, 0, d.Length, SocketFlags.None); break;
            }
        }

        static void SendOob(Socket s, byte[] d, int cut)
        {
            var head = new byte[cut + 1];
            Buffer.BlockCopy(d, 0, head, 0, cut);
            head[cut] = (byte)'a';
            s.Send(head, 0, head.Length, SocketFlags.OutOfBand);
            s.Send(d, cut, d.Length - cut, SocketFlags.None);
        }

        static void SendRecords(Socket s, byte[] d, int cut)
        {
            int body = (d[3] << 8) | d[4];
            int a = cut - 5, b = body - a;
            if (a <= 0 || b <= 0 || body + 5 > d.Length) { s.Send(d); return; }
            var o = new byte[d.Length + 5];
            Buffer.BlockCopy(d, 0, o, 0, cut);
            o[3] = (byte)(a >> 8); o[4] = (byte)a;
            o[cut] = d[0]; o[cut + 1] = d[1]; o[cut + 2] = d[2];
            o[cut + 3] = (byte)(b >> 8); o[cut + 4] = (byte)b;
            Buffer.BlockCopy(d, cut, o, cut + 5, d.Length - cut);
            s.Send(o, 0, 1, SocketFlags.None);
            s.Send(o, 1, cut - 1, SocketFlags.None);
            s.Send(o, cut, o.Length - cut, SocketFlags.None);
        }

        static int CutPoint(byte[] d)
        {
            int at, len;
            if (FindSni(d, out at, out len)) return at + Math.Max(1, len / 2);
            return Math.Max(6, Math.Min(d.Length / 2, 64));
        }

        public static bool FindSni(byte[] d, out int at, out int len)
        {
            at = len = 0;
            try
            {
                if (d[0] != 0x16 || d[5] != 1) return false;
                int p = 43;
                p += 1 + d[p];
                p += 2 + ((d[p] << 8) | d[p + 1]);
                p += 1 + d[p];
                int end = p + 2 + ((d[p] << 8) | d[p + 1]);
                p += 2;
                while (p + 4 <= end)
                {
                    int type = (d[p] << 8) | d[p + 1], size = (d[p + 2] << 8) | d[p + 3];
                    if (type == 0)
                    {
                        len = (d[p + 7] << 8) | d[p + 8];
                        at = p + 9;
                        return len > 0 && at + len <= d.Length;
                    }
                    p += 4 + size;
                }
            }
            catch (IndexOutOfRangeException) { }
            return false;
        }
    }

    // Hangi sitede hangi yöntemin çalıştığını yalnızca bellekte tutar, diske yazmaz.
    static class Learned
    {
        static readonly ConcurrentDictionary<string, int> hosts = new ConcurrentDictionary<string, int>(StringComparer.OrdinalIgnoreCase);
        static readonly ConcurrentDictionary<string, int> domains = new ConcurrentDictionary<string, int>(StringComparer.OrdinalIgnoreCase);

        static readonly HashSet<string> secondLevel = new HashSet<string>(StringComparer.OrdinalIgnoreCase)
            { "com", "co", "org", "net", "gov", "edu", "gen", "web", "ac", "bel", "k12", "av", "dr", "info", "biz" };

        static Learned() { Reset(); }

        public static void Reset()
        {
            hosts.Clear();
            domains.Clear();
            // Engelli olduğu bilinen siteler ilk açılışta da beklemesin.
            foreach (string d in new[] { "discord.com", "discord.gg", "discordapp.com", "discordapp.net", "discord.media", "roblox.com", "rbxcdn.com", "wattpad.com" })
                domains[d] = Bypass.OobFirst;
        }

        public static int[] Order(string host, out bool known)
        {
            int first;
            known = hosts.TryGetValue(host, out first);
            if (!known && !domains.TryGetValue(Domain(host), out first)) first = Bypass.Plain;
            var order = new int[Bypass.Count];
            order[0] = first;
            for (int m = 0, i = 1; m < Bypass.Count; m++) if (m != first) order[i++] = m;
            return order;
        }

        public static void Remember(string host, int method)
        {
            if (hosts.Count > 5000) hosts.Clear();
            hosts[host] = method;
            if (method != Bypass.Plain) domains[Domain(host)] = method;
        }

        public static void Forget(string host) { int m; hosts.TryRemove(host, out m); }

        public static int MethodOf(string host) { int m; return hosts.TryGetValue(host, out m) ? m : -1; }

        static string Domain(string host)
        {
            string[] p = host.Split('.');
            int n = p.Length;
            if (n <= 2) return host;
            bool three = p[n - 1].Length == 2 && secondLevel.Contains(p[n - 2]);
            return three ? p[n - 3] + "." + p[n - 2] + "." + p[n - 1] : p[n - 2] + "." + p[n - 1];
        }
    }
}
