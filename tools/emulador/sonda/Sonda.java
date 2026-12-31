import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.util.Random;

/**
 * Hace consultas de red como las haría cualquier app del celular (corre con el usuario `shell`, que
 * también pasa por la VPN). La usa prueba.py dentro del Android emulado.
 */
public class Sonda {
    static final Random RND = new Random();

    public static void main(String[] a) throws Exception {
        String r;
        switch (a[0]) {
            case "dns": r = resolve(a[1]); break;
            case "udp": r = raw(a[1], a[2], a.length > 3 ? Integer.parseInt(a[3]) : 1, false); break;
            case "tcp": r = raw(a[1], a[2], a.length > 3 ? Integer.parseInt(a[3]) : 1, true); break;
            case "connect": r = connect(a[1], Integer.parseInt(a[2]), Integer.parseInt(a[3])); break;
            case "http": r = http(a[1]); break;
            case "loop": loop(Integer.parseInt(a[1]), Integer.parseInt(a[2]), a[3], a[4], a[5]); return;
            case "hold": hold(a[1], Integer.parseInt(a[2]), Integer.parseInt(a[3])); return;
            default: r = "orden desconocida";
        }
        System.out.println(r);
    }

    static String resolve(String name) {
        long t = SystemClock.elapsedRealtime();
        try {
            StringBuilder sb = new StringBuilder();
            for (InetAddress i : InetAddress.getAllByName(name)) sb.append(i.getHostAddress()).append(',');
            return "OK " + sb + " " + (SystemClock.elapsedRealtime() - t) + "ms";
        } catch (Throwable e) {
            return "NO " + e.getClass().getSimpleName() + " " + (SystemClock.elapsedRealtime() - t) + "ms";
        }
    }

    static byte[] query(int id, String name, int type) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(b);
        d.writeShort(id); d.writeShort(0x0100); d.writeShort(1); d.writeShort(0); d.writeShort(0); d.writeShort(0);
        for (String l : name.split("\\.")) { d.writeByte(l.length()); d.writeBytes(l); }
        d.writeByte(0); d.writeShort(type); d.writeShort(1);
        return b.toByteArray();
    }

    /** Consulta armada a mano contra un servidor concreto, salteando el resolutor de Android. */
    static String raw(String server, String name, int type, boolean tcp) {
        long t = SystemClock.elapsedRealtime();
        int id = RND.nextInt(0xFFFF);
        try {
            byte[] q = query(id, name, type);
            byte[] r;
            int n;
            if (tcp) {
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress(server, 53), 5000);
                    s.setSoTimeout(6000);
                    DataOutputStream o = new DataOutputStream(s.getOutputStream());
                    ByteArrayOutputStream one = new ByteArrayOutputStream();
                    new DataOutputStream(one).writeShort(q.length);
                    one.write(q);
                    o.write(one.toByteArray());
                    o.flush();
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    n = in.readUnsignedShort();
                    r = new byte[n];
                    in.readFully(r);
                }
            } else {
                try (DatagramSocket s = new DatagramSocket()) {
                    s.setSoTimeout(6000);
                    s.send(new DatagramPacket(q, q.length, InetAddress.getByName(server), 53));
                    DatagramPacket p = new DatagramPacket(new byte[4096], 4096);
                    s.receive(p);
                    r = p.getData();
                    n = p.getLength();
                }
            }
            long ms = SystemClock.elapsedRealtime() - t;
            int rid = ((r[0] & 255) << 8) | (r[1] & 255);
            int flags = ((r[2] & 255) << 8) | (r[3] & 255);
            int answers = ((r[6] & 255) << 8) | (r[7] & 255);
            return "RESP id=" + (rid == id ? "bien" : "MAL") + " rcode=" + (flags & 15) + " tc=" + ((flags >> 9) & 1)
                + " an=" + answers + " len=" + n + " a=" + firstA(r, n, answers) + " " + ms + "ms";
        } catch (Throwable e) {
            return "NO " + e.getClass().getSimpleName() + " " + e.getMessage() + " " + (SystemClock.elapsedRealtime() - t) + "ms";
        }
    }

    static int skipName(byte[] r, int p) {
        while (true) {
            int l = r[p] & 255;
            if (l == 0) return p + 1;
            if ((l & 0xC0) == 0xC0) return p + 2;
            p += l + 1;
        }
    }

    static String firstA(byte[] r, int n, int answers) {
        try {
            int p = skipName(r, 12) + 4;
            for (int i = 0; i < answers; i++) {
                p = skipName(r, p);
                int type = ((r[p] & 255) << 8) | (r[p + 1] & 255);
                int len = ((r[p + 8] & 255) << 8) | (r[p + 9] & 255);
                p += 10;
                if (type == 1 && len == 4) return (r[p] & 255) + "." + (r[p + 1] & 255) + "." + (r[p + 2] & 255) + "." + (r[p + 3] & 255);
                p += len;
            }
        } catch (Throwable ignored) { }
        return "-";
    }

    static String connect(String host, int port, int timeout) {
        long t = SystemClock.elapsedRealtime();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(InetAddress.getByName(host), port), timeout);
            return "ABIERTO " + (SystemClock.elapsedRealtime() - t) + "ms";
        } catch (Throwable e) {
            return "CERRADO " + e.getClass().getSimpleName() + " " + (SystemClock.elapsedRealtime() - t) + "ms";
        }
    }

    /** Pide una página http con un socket a mano: el cliente web de Android 16 se cuelga en un proceso como este. */
    static String http(String url) {
        long t = SystemClock.elapsedRealtime();
        StringBuilder errors = new StringBuilder();
        try {
            URL u = new URL(url);
            for (InetAddress i : InetAddress.getAllByName(u.getHost())) {
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress(i, 80), 5000);
                    s.setSoTimeout(8000);
                    s.getOutputStream().write(("GET " + u.getFile() + " HTTP/1.1\r\nHost: " + u.getHost()
                        + "\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n").getBytes("US-ASCII"));
                    String line = new BufferedReader(new InputStreamReader(s.getInputStream(), "US-ASCII")).readLine();
                    return "HTTP " + line.split(" ")[1] + " " + i.getHostAddress() + " " + (SystemClock.elapsedRealtime() - t) + "ms";
                } catch (Throwable e) {
                    errors.append(i.getHostAddress()).append(' ').append(e.getClass().getSimpleName()).append(' ');
                }
            }
        } catch (Throwable e) {
            errors.append(e.getClass().getSimpleName()).append(' ');
        }
        return "NO " + errors + (SystemClock.elapsedRealtime() - t) + "ms";
    }

    static synchronized void line(String s) { System.out.println(s); System.out.flush(); }

    /**
     * Consulta sin parar un dominio permitido (P) y uno bloqueado por una regla (B), con nombres que no se repiten,
     * y a la vez uno que LockSuite frena siempre (C): ese dice si las consultas ya pasan por ella.
     */
    static void loop(int seconds, int period, final String good, final String bad, final String always) throws Exception {
        long end = SystemClock.elapsedRealtime() + seconds * 1000L;
        while (SystemClock.elapsedRealtime() < end) {
            final long at = SystemClock.elapsedRealtime();
            final String unique = "x" + Integer.toHexString(RND.nextInt()) + ".";
            for (final String[] x : new String[][] {{"P", unique + good}, {"B", unique + bad}, {"C", always}}) {
                new Thread(() -> line(at + " " + x[0] + " " + resolve(x[1]))).start();
            }
            Thread.sleep(period);
        }
        Thread.sleep(6000);
        line("FIN");
        System.exit(0);
    }

    /**
     * Usa UNA sola conexión, que no pasa por la VPN, para un pedido cada segundo y medio, y avisa si se corta.
     * Abierta y callada no sirve: el servidor la cierra solo a los 10 s.
     */
    static void hold(String host, int port, int seconds) throws Exception {
        long t0 = SystemClock.elapsedRealtime();
        int answers = 0;
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(InetAddress.getByName(host), port), 8000);
            s.setSoTimeout(8000);
            line("ABIERTA " + s.getLocalAddress().getHostAddress());
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), "US-ASCII"));
            while (SystemClock.elapsedRealtime() - t0 < seconds * 1000L) {
                s.getOutputStream().write(("GET /generate_204 HTTP/1.1\r\nHost: " + host + "\r\n\r\n").getBytes("US-ASCII"));
                String l = in.readLine();
                if (l == null) throw new java.io.EOFException("la cerró el servidor");
                while (l != null && !l.isEmpty()) l = in.readLine();
                answers++;
                Thread.sleep(1500);
            }
            line("SIGUE a los " + (SystemClock.elapsedRealtime() - t0) + "ms, " + answers + " respuestas");
        } catch (Throwable e) {
            line("CORTADA " + e.getClass().getSimpleName() + " " + e.getMessage() + " a los "
                + (SystemClock.elapsedRealtime() - t0) + "ms, " + answers + " respuestas");
        }
    }
}
