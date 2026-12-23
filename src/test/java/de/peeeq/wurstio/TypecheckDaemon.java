package de.peeeq.wurstio;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Stand-in for the separately shipped compiler. Split a UTF-8 character across response frames. */
public class TypecheckDaemon {
    public static void main(String[] args) throws Exception {
        String token = new DataInputStream(System.in).readUTF();
        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(20000);
            new DataOutputStream(System.out).writeInt(server.getLocalPort());
            System.out.flush();
            int runs = 0;
            while (true) {
                try (var client = server.accept()) {
                    var in = new DataInputStream(client.getInputStream());
                    var out = new DataOutputStream(client.getOutputStream());
                    if (!in.readUTF().equals(token)) throw new AssertionError();
                    out.writeInt(1);
                    if (in.read() != 1) return;
                    if (args[0].equals("crash")) break;
                    String text = args[0] + ":" + ++runs + " ü\r\n" + Files.readString(Path.of("source"));
                    for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
                        out.writeInt(1);
                        out.write(b);
                    }
                    out.writeInt(runs == 2 ? -1 : 0);
                }
            }
        }
        // A retiring VM can close its listener before the OS reports that it has exited.
        Thread.sleep(500);
    }
}
