package tr.mordpi;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Arrays;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Ekrandaki ölçümler. Bu soketler korunmaz, yani diğer uygulamalar gibi tünelden geçer. */
final class Checks {
    static final int NO_REPLY = -1, REDIRECTED = -2;

    private Checks() { }

    /** Programın eklediği gecikme: küçük paketler tünelden geçip motordan geri döner. */
    static final class Probe {
        private Socket line;

        /** 9 gidiş-dönüşün ortancası (ms). */
        double measure(InetAddress echo) throws IOException {
            if (line == null) {
                line = new Socket();
                line.setTcpNoDelay(true);
                line.connect(new InetSocketAddress(echo, 7), 2_000);
                line.setSoTimeout(2_000);
            }
            try {
                double[] ms = new double[9];
                byte[] b = new byte[16];
                InputStream in = line.getInputStream();
                for (int i = 0; i < ms.length; i++) {
                    long t = System.nanoTime();
                    line.getOutputStream().write(b);
                    for (int got = 0; got < 16; ) {
                        int n = in.read(b, got, 16 - got);
                        if (n < 0) throw new IOException("kapandi");
                        got += n;
                    }
                    ms[i] = (System.nanoTime() - t) / 1e6;
                }
                Arrays.sort(ms);
                return ms[4];
            } catch (IOException e) { close(); throw e; }
        }

        void close() { if (line != null) try { line.close(); } catch (IOException ignored) { } line = null; }
    }

    /** Siteye güvenli bağlantı süresi (ms) ya da NO_REPLY / REDIRECTED. */
    static int site(String host) {
        long t = System.nanoTime();
        try (Socket raw = new Socket()) {
            raw.setTcpNoDelay(true);
            raw.connect(new InetSocketAddress(InetAddress.getByName(host), 443), 5_000);
            raw.setSoTimeout(7_000);
            try (SSLSocket s = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(raw, host, 443, true)) {
                SSLParameters p = s.getSSLParameters();
                p.setEndpointIdentificationAlgorithm("HTTPS");
                s.setSSLParameters(p);
                s.startHandshake();
                return (int) ((System.nanoTime() - t) / 1_000_000);
            }
        } catch (SSLException e) {
            for (Throwable x = e; x != null; x = x.getCause()) if (x instanceof java.security.cert.CertificateException) return REDIRECTED;
            return e instanceof javax.net.ssl.SSLPeerUnverifiedException ? REDIRECTED : NO_REPLY;
        } catch (IOException e) { return NO_REPLY; }
    }
}
