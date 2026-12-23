package tr.mordpi;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.channels.SocketChannel;
import java.util.List;

/** Motorun Android'den istediği az sayıda şey. Motorun kendisi saf Java'dır, bilgisayarda da denenebilir. */
interface Host {
    /** Soketi tünelin dışında tutar; yoksa kendi trafiğimiz yine bize gelir. */
    void protect(Socket s) throws IOException;

    void protect(DatagramSocket s) throws IOException;

    /** Tamponu gönderir; son bayt TCP "acil" baytıdır. */
    void sendOob(SocketChannel c, byte[] b) throws IOException;

    /** Bağlı olunan ağın kendi DNS sunucuları (şifreli DNS'e ulaşılamazsa). */
    List<InetAddress> networkDns();

    /** Yeni bağlantıların şu an kullandığı ağ (Wi-Fi, mobil...); bilinmiyorsa null. */
    Object network();

    /** Motor kapatılmadığı hâlde durdu; tünel yenilenmeli. */
    void broken(Throwable why);

    /** Çağıran iş parçacığını öne alır. */
    void boost();

    /** Sanal ağ arayüzü: her okuma ve yazma tek bir IP paketidir. */
    interface Tun {
        /** Okunacak paket gelene dek bekler; kapanınca false. */
        boolean await() throws IOException;
        /** Beklemeden okur: paket yoksa 0, kapandıysa -1. */
        int read(byte[] b) throws IOException;
        void write(byte[] b, int len) throws IOException;
    }
}
