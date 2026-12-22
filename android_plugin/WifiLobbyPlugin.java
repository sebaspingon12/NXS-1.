package com.losmedanos.brote2d;

import android.util.Base64;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Servidor WebSocket (RFC 6455) nativo para Multijugador Local por IP.
 * Permite que tanto otros APK como navegadores (ws://IP:8765) se conecten directo.
 */
@CapacitorPlugin(name = "WifiLobby")
public class WifiLobbyPlugin extends Plugin {

    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private ServerSocket server;
    private volatile boolean hosting = false;
    private volatile int hostGeneration = 0;
    private final Map<String, Socket> peers = new ConcurrentHashMap<>();
    private final ExecutorService sendExecutor = Executors.newSingleThreadExecutor();

    private boolean isPrivateIpv4(String ip) {
        return ip.startsWith("192.168.") || ip.startsWith("10.")
            || ip.matches("^172\\.(1[6-9]|2[0-9]|3[0-1])\\..*");
    }

    private boolean isIgnoredInterface(String name) {
        String n = name == null ? "" : name.toLowerCase();
        return n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("tun")
            || n.startsWith("ppp") || n.startsWith("dummy") || n.startsWith("lo")
            || n.startsWith("v4-");
    }

    private List<String> findLocalIps() {
        List<String> preferred = new ArrayList<>();
        List<String> secondary = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                String name = ni.getName() == null ? "" : ni.getName().toLowerCase();
                if (isIgnoredInterface(name)) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a.isLoopbackAddress() || !(a instanceof Inet4Address)) continue;
                    String ip = a.getHostAddress();
                    if (ip == null || ip.isEmpty()) continue;
                    if ((name.startsWith("wlan") || name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("eth")) && isPrivateIpv4(ip)) {
                        if (!preferred.contains(ip)) preferred.add(ip);
                    } else if (isPrivateIpv4(ip)) {
                        if (!secondary.contains(ip)) secondary.add(ip);
                    }
                }
            }
        } catch (Exception e) { }
        preferred.addAll(secondary);
        return preferred;
    }

    @PluginMethod
    public void getLocalIp(PluginCall call) {
        List<String> ips = findLocalIps();
        JSObject res = new JSObject();
        res.put("ip", ips.isEmpty() ? "" : ips.get(0));
        JSArray arr = new JSArray();
        for (String ip : ips) arr.put(ip);
        res.put("ips", arr);
        call.resolve(res);
    }

    @PluginMethod
    public void host(PluginCall call) {
        Integer p = call.getInt("port");
        final int port = p == null ? 8765 : p;
        new Thread(() -> {
            cleanupAll();
            try { Thread.sleep(60); } catch (InterruptedException ignore) { }
            final int myGen = ++hostGeneration;
            final ServerSocket srv;
            try {
                srv = new ServerSocket();
                srv.setReuseAddress(true);
                srv.bind(new InetSocketAddress("0.0.0.0", port));
            } catch (Exception e) {
                call.reject("No se pudo abrir el puerto " + port + ": " + e.getMessage());
                return;
            }
            synchronized (WifiLobbyPlugin.this) {
                server = srv;
                hosting = true;
            }
            new Thread(() -> {
                while (hosting && hostGeneration == myGen && !srv.isClosed()) {
                    try {
                        Socket sock = srv.accept();
                        if (hostGeneration != myGen) {
                            try { sock.close(); } catch (Exception ignore) { }
                            break;
                        }
                        try {
                            sock.setTcpNoDelay(true);
                            sock.setKeepAlive(true);
                        } catch (Exception ignore) { }
                        new Thread(() -> handleClient(sock)).start();
                    } catch (Exception e) {
                        if (hostGeneration == myGen) {
                            hosting = false;
                        }
                        break;
                    }
                }
            }).start();
            List<String> ips = findLocalIps();
            JSObject res = new JSObject();
            res.put("ip", ips.isEmpty() ? "" : ips.get(0));
            JSArray arr = new JSArray();
            for (String ip : ips) arr.put(ip);
            res.put("ips", arr);
            res.put("port", port);
            call.resolve(res);
        }).start();
    }

    @PluginMethod
    public void send(PluginCall call) {
        final String data = call.getString("data", "");
        final String to = call.getString("to", null);
        sendExecutor.execute(() -> {
            if (to != null) {
                Socket s = peers.get(to);
                if (s != null) sendWsFrame(s, 0x1, data.getBytes(StandardCharsets.UTF_8));
            } else {
                byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
                for (Socket s : peers.values()) sendWsFrame(s, 0x1, bytes);
            }
        });
        call.resolve();
    }

    @PluginMethod
    public void disconnect(PluginCall call) {
        new Thread(() -> {
            cleanupAll();
            call.resolve();
        }).start();
    }

    @Override
    protected void handleOnDestroy() {
        cleanupAll();
        sendExecutor.shutdownNow();
        super.handleOnDestroy();
    }

    private synchronized void cleanupAll() {
        hostGeneration++;
        hosting = false;
        try { if (server != null) server.close(); } catch (Exception e) { }
        server = null;
        for (Socket s : peers.values()) {
            try { s.close(); } catch (Exception e) { }
        }
        peers.clear();
    }

    private void handleClient(Socket sock) {
        String addr = sock.getInetAddress().getHostAddress() + ":" + sock.getPort();
        boolean registered = false;
        try {
            BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();

            // Leer cabecera HTTP del handshake WebSocket
            ByteArrayOutputStream hdrBuf = new ByteArrayOutputStream();
            int prev3 = 0, prev2 = 0, prev1 = 0, b;
            while ((b = in.read()) != -1) {
                hdrBuf.write(b);
                if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') break;
                prev3 = prev2; prev2 = prev1; prev1 = b;
                if (hdrBuf.size() > 8192) break;
            }
            String headers = hdrBuf.toString("UTF-8");
            String wsKey = null;
            for (String line : headers.split("\r\n")) {
                int idx = line.indexOf(':');
                if (idx > 0 && line.substring(0, idx).trim().equalsIgnoreCase("Sec-WebSocket-Key")) {
                    wsKey = line.substring(idx + 1).trim();
                }
            }
            if (wsKey == null) {
                String body = "BROTE: LOS MEDANOS - Sala IP activa en puerto " + sock.getLocalPort();
                String resp = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: "
                    + body.getBytes(StandardCharsets.UTF_8).length + "\r\nConnection: close\r\n\r\n" + body;
                out.write(resp.getBytes(StandardCharsets.UTF_8));
                out.flush();
                sock.close();
                return;
            }

            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] hash = sha1.digest((wsKey + WS_GUID).getBytes(StandardCharsets.UTF_8));
            String accept = Base64.encodeToString(hash, Base64.NO_WRAP);
            String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
            out.write(resp.getBytes(StandardCharsets.UTF_8));
            out.flush();

            peers.put(addr, sock);
            registered = true;
            JSObject joinEv = new JSObject();
            joinEv.put("address", addr);
            notifyListeners("wifiPlayerJoined", joinEv);

            // Bucle de lectura de frames WebSocket
            while (hosting && !sock.isClosed()) {
                int b0 = in.read();
                if (b0 == -1) break;
                int b1 = in.read();
                if (b1 == -1) break;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    len = ((readByte(in) & 0xFF) << 8) | (readByte(in) & 0xFF);
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | (readByte(in) & 0xFF);
                }
                if (len < 0 || len > 512 * 1024) break;
                byte[] mask = new byte[4];
                if (masked) readFully(in, mask);
                byte[] payload = new byte[(int) len];
                readFully(in, payload);
                if (masked) {
                    for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                }
                if (opcode == 0x8) { // Close
                    break;
                } else if (opcode == 0x9) { // Ping -> Pong
                    sendWsFrame(sock, 0xA, payload);
                } else if (opcode == 0x1) { // Text
                    String msg = new String(payload, StandardCharsets.UTF_8);
                    if ("{\"t\":\"ping\"}".equals(msg)) {
                        sendWsFrame(sock, 0x1, "{\"t\":\"pong\"}".getBytes(StandardCharsets.UTF_8));
                        continue;
                    }
                    JSObject ev = new JSObject();
                    ev.put("from", addr);
                    ev.put("data", msg);
                    notifyListeners("wifiMessage", ev);
                }
            }
        } catch (Exception e) {
            // desconexión
        } finally {
            try { sock.close(); } catch (Exception ignore) { }
            if (registered) {
                peers.remove(addr);
                JSObject leftEv = new JSObject();
                leftEv.put("address", addr);
                notifyListeners("wifiPlayerLeft", leftEv);
            }
        }
    }

    private int readByte(InputStream in) throws Exception {
        int v = in.read();
        if (v == -1) throw new EOFException();
        return v;
    }

    private void readFully(InputStream in, byte[] buf) throws Exception {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n == -1) throw new EOFException();
            off += n;
        }
    }

    private void sendWsFrame(Socket sock, int opcode, byte[] payload) {
        try {
            synchronized (sock) {
                if (sock.isClosed()) return;
                OutputStream out = sock.getOutputStream();
                out.write(0x80 | (opcode & 0x0F));
                int len = payload.length;
                if (len < 126) {
                    out.write(len);
                } else if (len <= 65535) {
                    out.write(126);
                    out.write((len >> 8) & 0xFF);
                    out.write(len & 0xFF);
                } else {
                    out.write(127);
                    for (int i = 7; i >= 0; i--) out.write((int) (((long) len >> (8 * i)) & 0xFF));
                }
                out.write(payload);
                out.flush();
            }
        } catch (Exception e) {
            try { sock.close(); } catch (Exception ignore) { }
        }
    }
}
