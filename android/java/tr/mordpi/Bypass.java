package tr.mordpi;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;

/** TLS'in ilk paketini denetim cihazının okuyamayacağı, sunucunun ise sorunsuz birleştirdiği biçimlerde gönderir. */
final class Bypass {
    static final int PLAIN = 0;      // olduğu gibi
    static final int OOB_FIRST = 1;  // ilk bayttan sonra araya acil (OOB) bayt koyarak
    static final int TLS_REC = 2;    // iki ayrı TLS kaydına bölerek
    static final int OOB_MID = 3;    // acil bayt, site adının ortasında
    static final int SPLIT = 4;      // düz TCP bölmesi
    static final int COUNT = 5;

    private Bypass() { }

    static void send(Host h, SocketChannel c, byte[] d, int method) throws IOException {
        switch (method) {
            case OOB_FIRST: oob(h, c, d, 1); break;
            case OOB_MID: oob(h, c, d, cutPoint(d)); break;
            case TLS_REC: records(c, d, cutPoint(d)); break;
            case SPLIT: {
                int cut = cutPoint(d);
                write(c, d, 0, 1);
                write(c, d, 1, cut - 1);
                write(c, d, cut, d.length - cut);
                break;
            }
            default: write(c, d, 0, d.length);
        }
    }

    private static void oob(Host h, SocketChannel c, byte[] d, int cut) throws IOException {
        byte[] head = new byte[cut + 1];
        System.arraycopy(d, 0, head, 0, cut);
        head[cut] = 'a';
        h.sendOob(c, head);
        write(c, d, cut, d.length - cut);
    }

    private static void records(SocketChannel c, byte[] d, int cut) throws IOException {
        int body = u16(d, 3), a = cut - 5, b = body - a;
        if (a <= 0 || b <= 0 || body + 5 > d.length) { write(c, d, 0, d.length); return; }
        byte[] o = new byte[d.length + 5];
        System.arraycopy(d, 0, o, 0, cut);
        o[3] = (byte) (a >> 8); o[4] = (byte) a;
        o[cut] = d[0]; o[cut + 1] = d[1]; o[cut + 2] = d[2];
        o[cut + 3] = (byte) (b >> 8); o[cut + 4] = (byte) b;
        System.arraycopy(d, cut, o, cut + 5, d.length - cut);
        write(c, o, 0, 1);
        write(c, o, 1, cut - 1);
        write(c, o, cut, o.length - cut);
    }

    static void write(SocketChannel c, byte[] d, int at, int len) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(d, at, len);
        while (b.hasRemaining()) if (c.write(b) == 0) throw new IOException("gonderim tamponu dolu");
    }

    private static int cutPoint(byte[] d) {
        int[] s = sni(d);
        return s != null ? s[0] + Math.max(1, s[1] / 2) : Math.max(6, Math.min(d.length / 2, 64));
    }

    static String hostOf(byte[] hello) {
        int[] s = sni(hello);
        return s == null ? null : new String(hello, s[0], s[1], StandardCharsets.US_ASCII);
    }

    /** ClientHello içindeki site adının {konum, uzunluk} bilgisi. */
    private static int[] sni(byte[] d) {
        try {
            if (d[0] != 0x16 || d[5] != 1) return null;
            int p = 43;
            p += 1 + (d[p] & 255);
            p += 2 + u16(d, p);
            p += 1 + (d[p] & 255);
            int end = p + 2 + u16(d, p);
            p += 2;
            while (p + 4 <= end) {
                int type = u16(d, p), size = u16(d, p + 2);
                if (type == 0) {
                    int len = u16(d, p + 7), at = p + 9;
                    return len > 0 && at + len <= d.length ? new int[]{at, len} : null;
                }
                p += 4 + size;
            }
        } catch (ArrayIndexOutOfBoundsException ignored) { }
        return null;
    }

    /** Düz HTTP isteğinde "Host:" değerinin ortası; bulunamazsa 0. */
    static int httpCut(byte[] d) {
        String s = new String(d, 0, Math.min(d.length, 4096), StandardCharsets.ISO_8859_1);
        int at = s.toLowerCase(java.util.Locale.ROOT).indexOf("\r\nhost:");
        if (at < 0) return 0;
        int end = s.indexOf("\r\n", at + 7);
        return end < 0 ? 0 : at + 7 + (end - at - 7) / 2;
    }

    static int u16(byte[] b, int at) { return (b[at] & 255) << 8 | (b[at + 1] & 255); }
}
