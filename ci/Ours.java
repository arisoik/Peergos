import com.sun.net.httpserver.*;
import java.net.*;
import java.util.*;

/** Opens the two servers the way the change does, says what happened, and answers OURS until stdin closes */
public class Ours {
    static HttpServer open(String address, int port) {
        try {
            HttpServer s = HttpServer.create(new InetSocketAddress(InetAddress.getByName(address), port), 10);
            s.createContext("/", e -> { byte[] b = "OURS".getBytes(); e.sendResponseHeaders(200, b.length); e.getResponseBody().write(b); e.close(); });
            s.start();
            System.out.print(address + "=ok ");
            return s;
        } catch (Exception e) {
            System.out.print(address + "=" + e.getClass().getSimpleName() + "(" + e.getMessage() + ") ");
            return null;
        }
    }
    static String isFree(String address, int port) {
        try (ServerSocket s = new ServerSocket()) {
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(address, port));
            return "free";
        } catch (Exception e) {
            return "taken";
        }
    }
    public static void main(String[] a) throws Exception {
        int port = Integer.parseInt(a[0]);
        if (a.length > 1) {
            System.out.println("localhost resolves to " + Arrays.toString(InetAddress.getAllByName("localhost")) + ", the server binds "
                    + new InetSocketAddress("localhost", port).getAddress() + ", interface of ::1 " + NetworkInterface.getByInetAddress(InetAddress.getByName("::1")));
            return;
        }
        System.out.print("isFree v4 " + isFree("127.0.0.1", port) + " v6 " + isFree("::1", port) + " | ");
        open("127.0.0.1", port);
        open("::1", port);
        System.out.println();
        System.out.flush();
        while (System.in.read() >= 0) ;
        System.exit(0);
    }
}
