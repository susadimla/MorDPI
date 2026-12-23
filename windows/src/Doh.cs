using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Threading.Tasks;

namespace MorDPI
{
    // Şifreli DNS (DNS-over-HTTPS). Sağlayıcının sahte DNS yanıtlarını devre dışı bırakır.
    // Yanıtlar önbellekte tutulur; süresi yeni dolan kayıt hemen kullanılır, arka planda tazelenir.
    static class Doh
    {
        sealed class Entry { public IPAddress[] Ips; public long Expires; }

        const long StaleMs = 30 * 60 * 1000;
        // Google önce: sana en yakın CDN sunucusunu verir. Cloudflare yedek; konumu iletmediği için uzak sunucu verebiliyor.
        static readonly string[] servers = { "https://8.8.8.8/dns-query?dns=", "https://1.1.1.1/dns-query?dns=" };
        static readonly ConcurrentDictionary<string, Entry> cache = new ConcurrentDictionary<string, Entry>(StringComparer.OrdinalIgnoreCase);
        static readonly Dictionary<string, Task<IPAddress[]>> pending = new Dictionary<string, Task<IPAddress[]>>(StringComparer.OrdinalIgnoreCase);
        static readonly HttpClient http;

        static Doh()
        {
            ServicePointManager.DefaultConnectionLimit = 32;
            ServicePointManager.Expect100Continue = false;
            ServicePointManager.UseNagleAlgorithm = false;
            ServicePointManager.MaxServicePointIdleTime = 10 * 60 * 1000;
            http = new HttpClient(new HttpClientHandler { UseProxy = false, UseCookies = false });
            http.Timeout = TimeSpan.FromSeconds(4);
            http.DefaultRequestHeaders.Accept.Add(new MediaTypeWithQualityHeaderValue("application/dns-message"));
        }

        static long Now { get { return System.Diagnostics.Stopwatch.GetTimestamp() / (System.Diagnostics.Stopwatch.Frequency / 1000); } }

        public static void Clear() { cache.Clear(); }

        // Sunuculara bağlantıyı önceden kurar; ilk site beklemeden açılır.
        public static void Warm()
        {
            foreach (string s in servers) Ask(s, "example.com", 1).ContinueWith(t => { var ignored = t.Exception; });
        }

        public static Task<IPAddress[]> Resolve(string host)
        {
            IPAddress ip;
            if (IPAddress.TryParse(host, out ip)) return Task.FromResult(new[] { ip });
            Entry e;
            if (cache.TryGetValue(host, out e))
            {
                long now = Now;
                if (now < e.Expires) return Task.FromResult(e.Ips);
                if (now < e.Expires + StaleMs) { Refresh(host); return Task.FromResult(e.Ips); }
            }
            return Refresh(host);
        }

        static Task<IPAddress[]> Refresh(string host)
        {
            lock (pending)
            {
                Task<IPAddress[]> t;
                if (pending.TryGetValue(host, out t)) return t;
                t = Lookup(host);
                pending[host] = t;
                t.ContinueWith(x => { var ignored = x.Exception; lock (pending) pending.Remove(host); });
                return t;
            }
        }

        static async Task<IPAddress[]> Lookup(string host)
        {
            bool local = host.IndexOf('.') < 0 || host.EndsWith(".local", StringComparison.OrdinalIgnoreCase);
            if (!local)
            {
                Entry e = await Race(host, 1).ConfigureAwait(false);
                if (e != null && e.Ips.Length == 0) e = await Race(host, 28).ConfigureAwait(false);
                if (e != null && e.Ips.Length > 0) { cache[host] = e; return e.Ips; }
            }
            return await Dns.GetHostAddressesAsync(host).ConfigureAwait(false);
        }

        // Önce ilk sunucu; 300 ms içinde yanıt yoksa ikincisi de sorulur, erken gelen kazanır.
        static async Task<Entry> Race(string host, int type)
        {
            var live = new List<Task> { Ask(servers[0], host, type) };
            int next = 1;
            while (live.Count > 0)
            {
                Task timer = next < servers.Length ? Task.Delay(300) : null;
                var wait = new List<Task>(live);
                if (timer != null) wait.Add(timer);
                Task done = await Task.WhenAny(wait).ConfigureAwait(false);
                if (done != timer)
                {
                    live.Remove(done);
                    if (done.Status == TaskStatus.RanToCompletion)
                    {
                        foreach (Task t in live) { Task quiet = t.ContinueWith(x => { var ignored = x.Exception; }); }
                        return ((Task<Entry>)done).Result;
                    }
                    var seen = done.Exception;
                }
                if (next < servers.Length) live.Add(Ask(servers[next++], host, type));
            }
            return null;
        }

        static async Task<Entry> Ask(string server, string host, int type)
        {
            string q = Convert.ToBase64String(Query(host, type)).TrimEnd('=').Replace('+', '-').Replace('/', '_');
            byte[] r = await http.GetByteArrayAsync(server + q).ConfigureAwait(false);
            return Parse(r, type);
        }

        static byte[] Query(string host, int type)
        {
            var m = new MemoryStream();
            m.Write(new byte[] { 0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0 }, 0, 12);
            foreach (string label in new System.Globalization.IdnMapping().GetAscii(host.TrimEnd('.')).Split('.'))
            {
                m.WriteByte((byte)label.Length);
                foreach (char c in label) m.WriteByte((byte)c);
            }
            m.Write(new byte[] { 0, 0, (byte)type, 0, 1 }, 0, 5);
            return m.ToArray();
        }

        static Entry Parse(byte[] r, int type)
        {
            int rcode = r[3] & 15;
            if (rcode != 0 && rcode != 3) throw new InvalidDataException("DNS yanıtı: " + rcode);
            int questions = (r[4] << 8) | r[5], answers = (r[6] << 8) | r[7], p = 12;
            for (; questions > 0; questions--) p = SkipName(r, p) + 4;
            var ips = new List<IPAddress>();
            long ttl = 3600;
            for (; answers > 0; answers--)
            {
                p = SkipName(r, p);
                int t = (r[p] << 8) | r[p + 1];
                long life = ((long)r[p + 4] << 24) | ((long)r[p + 5] << 16) | ((long)r[p + 6] << 8) | r[p + 7];
                int size = (r[p + 8] << 8) | r[p + 9];
                p += 10;
                if (t == type && (size == 4 || size == 16))
                {
                    var b = new byte[size];
                    Buffer.BlockCopy(r, p, b, 0, size);
                    ips.Add(new IPAddress(b));
                    ttl = Math.Min(ttl, life);
                }
                p += size;
            }
            return new Entry { Ips = ips.ToArray(), Expires = Now + Math.Max(60, ttl) * 1000 };
        }

        static int SkipName(byte[] r, int p)
        {
            while (r[p] != 0)
            {
                if ((r[p] & 0xC0) == 0xC0) return p + 2;
                p += r[p] + 1;
            }
            return p + 1;
        }
    }
}
