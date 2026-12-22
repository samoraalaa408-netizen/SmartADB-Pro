package com.smartadb.pro;
import android.app.*;
import android.content.*;
import android.hardware.usb.*;
import android.os.*;
import android.webkit.*;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.util.*;

public class MainActivity extends Activity {
    private WebView webView;
    private String adbBin;
    private ServerSocket serverSocket;
    private boolean usbBridgeRunning = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        adbBin = getApplicationInfo().nativeLibraryDir + "/libadb.so";
        startUsbBridge();
        startEmbeddedServer();
        webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient());
        webView.loadUrl("http://127.0.0.1:5050");
        setContentView(webView);
    }

    private void startUsbBridge() {
        try {
            UsbManager manager = (UsbManager) getSystemService(Context.USB_SERVICE);
            HashMap<String, UsbDevice> devices = manager.getDeviceList();
            for (UsbDevice device : devices.values()) {
                if (!manager.hasPermission(device)) {
                    PendingIntent pi = PendingIntent.getBroadcast(this, 0, new Intent("com.smartadb.pro.USB_PERM"), 0);
                    manager.requestPermission(device, pi);
                    return;
                }
                for (int i = 0; i < device.getInterfaceCount(); i++) {
                    UsbInterface intf = device.getInterface(i);
                    // واجهة ADB القياسية في أندرويد (Class 255, Subclass 66, Protocol 1)
                    if (intf.getInterfaceClass() == 255 && intf.getInterfaceSubclass() == 66 && intf.getInterfaceProtocol() == 1) {
                        UsbEndpoint epIn = null, epOut = null;
                        for (int e = 0; e < intf.getEndpointCount(); e++) {
                            UsbEndpoint ep = intf.getEndpoint(e);
                            if (ep.getType() == 2) { // USB_ENDPOINT_XFER_BULK
                                if (ep.getDirection() == 128) epIn = ep; // USB_DIR_IN
                                else epOut = ep; // USB_DIR_OUT
                            }
                        }
                        if (epIn != null && epOut != null && !usbBridgeRunning) {
                            UsbDeviceConnection conn = manager.openDevice(device);
                            if (conn != null && conn.claimInterface(intf, true)) {
                                usbBridgeRunning = true;
                                final UsbEndpoint fIn = epIn, fOut = epOut;
                                new Thread(() -> runProxyLoop(conn, fIn, fOut)).start();
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    private void runProxyLoop(UsbDeviceConnection conn, UsbEndpoint epIn, UsbEndpoint epOut) {
        try (ServerSocket proxy = new ServerSocket(5556)) {
            new Thread(() -> {
                try { Thread.sleep(500); runAdb("connect", "127.0.0.1:5556"); } catch (Exception ignored) {}
            }).start();
            while (usbBridgeRunning) {
                Socket adbSock = proxy.accept();
                InputStream sIn = adbSock.getInputStream();
                OutputStream sOut = adbSock.getOutputStream();
                // خيط القراءة من كابل USB وإرساله إلى libadb.so
                Thread usbToSock = new Thread(() -> {
                    byte[] buf = new byte[16384];
                    while (!adbSock.isClosed()) {
                        int r = conn.bulkTransfer(epIn, buf, buf.length, 1000);
                        if (r > 0) {
                            try { sOut.write(buf, 0, r); sOut.flush(); } catch (Exception e) { break; }
                        }
                    }
                });
                usbToSock.start();
                // القراءة من libadb.so وإرساله عبر كابل USB
                byte[] header = new byte[24];
                while (!adbSock.isClosed()) {
                    if (readFully(sIn, header, 24) < 24) break;
                    int payloadLen = ByteBuffer.wrap(header, 12, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                    conn.bulkTransfer(epOut, header, 24, 2000);
                    if (payloadLen > 0 && payloadLen < 1048576) {
                        byte[] payload = new byte[payloadLen];
                        if (readFully(sIn, payload, payloadLen) < payloadLen) break;
                        conn.bulkTransfer(epOut, payload, payloadLen, 2000);
                    }
                }
                adbSock.close();
            }
        } catch (Exception ignored) { usbBridgeRunning = false; }
    }

    private int readFully(InputStream in, byte[] buf, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int r = in.read(buf, total, len - total);
            if (r == -1) return total;
            total += r;
        }
        return total;
    }

    private String runAdb(String... args) {
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(adbBin);
            cmd.addAll(Arrays.asList(args));
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.environment().put("HOME", getFilesDir().getAbsolutePath());
            pb.environment().put("TMPDIR", getFilesDir().getAbsolutePath());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            StringBuilder out = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) out.append(line).append("\n");
            p.waitFor();
            return out.toString().trim();
        } catch (Exception e) { return "Error: " + e.getMessage(); }
    }

    private String extractJson(String json, String key) {
        String search = "\"" + key + "\":\"";
        int idx = json.indexOf(search);
        if (idx == -1) return "";
        int start = idx + search.length();
        int end = json.indexOf("\"", start);
        return end == -1 ? "" : json.substring(start, end);
    }

    private String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
    }

    private void startEmbeddedServer() {
        new Thread(() -> {
            try {
                serverSocket = new ServerSocket(5050);
                while (!serverSocket.isClosed()) {
                    Socket client = serverSocket.accept();
                    new Thread(() -> handleClient(client)).start();
                }
            } catch (Exception ignored) {}
        }).start();
    }
    private void handleClient(Socket client) {
        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), "UTF-8"));
            OutputStream out = client.getOutputStream();
            String requestLine = in.readLine();
            if (requestLine == null) return;
            String path = requestLine.split(" ")[1];
            int len = 0; String line;
            while ((line = in.readLine()) != null && !line.isEmpty())
                if (line.toLowerCase().startsWith("content-length:")) len = Integer.parseInt(line.substring(15).trim());
            String body = "";
            if (len > 0) { char[] buf = new char[len]; in.read(buf, 0, len); body = new String(buf); }

            if (path.equals("/")) {
                InputStream is = getAssets().open("index.html");
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] b = new byte[4096]; int n;
                while ((n = is.read(b)) != -1) baos.write(b, 0, n);
                is.close();
                sendResponse(out, "text/html; charset=utf-8", baos.toByteArray());
            } else if (path.equals("/api/devices")) {
                startUsbBridge();
                if (usbBridgeRunning) runAdb("connect", "127.0.0.1:5556");
                String res = runAdb("devices", "-l");
                StringBuilder json = new StringBuilder("{\"devices\":[");
                boolean first = true;
                for (String l : res.split("\n")) {
                    if (l.contains("device") && !l.startsWith("List") && !l.contains("offline")) {
                        String[] p = l.trim().split("\\s+");
                        String serial = p[0], model = "Android", bat = "N/A";
                        for (String t : p) if (t.startsWith("model:")) model = t.substring(6);
                        if (serial.equals("127.0.0.1:5556")) model += " (USB OTG)";
                        for (String bl : runAdb("-s", serial, "shell", "dumpsys", "battery").split("\n"))
                            if (bl.contains("level:")) bat = bl.split(":")[1].trim() + "%";
                        if (!first) json.append(",");
                        json.append("{\"serial\":\"").append(serial).append("\",\"model\":\"").append(model).append("\",\"battery\":\"").append(bat).append("\"}");
                        first = false;
                    }
                }
                sendResponse(out, "application/json", json.append("]}").toString().getBytes("UTF-8"));
            } else if (path.equals("/api/wifi/pair")) {
                sendResponse(out, "application/json", ("{\"output\":\"" + escapeJson(runAdb("pair", extractJson(body, "ip_port"), extractJson(body, "code"))) + "\"}").getBytes("UTF-8"));
            } else if (path.equals("/api/wifi/connect")) {
                sendResponse(out, "application/json", ("{\"output\":\"" + escapeJson(runAdb("connect", extractJson(body, "ip_port"))) + "\"}").getBytes("UTF-8"));
            } else if (path.equals("/api/wifi/auto")) {
                String msg = "Use IP:Port (e.g. 192.168.1.4:5555)";
                for (String l : runAdb("mdns", "services").split("\n"))
                    if (l.contains("_adb-tls-connect._tcp")) { String[] pts = l.trim().split("\\s+"); msg = runAdb("connect", pts[pts.length - 1]); }
                sendResponse(out, "application/json", ("{\"output\":\"" + escapeJson(msg) + "\"}").getBytes("UTF-8"));
            } else if (path.equals("/api/action")) {
                String s = extractJson(body, "serial"), a = extractJson(body, "action"), v = extractJson(body, "value"), res = "";
                if (a.equals("lock")) res = runAdb("-s", s, "shell", "input", "keyevent", "26");
                else if (a.equals("home")) res = runAdb("-s", s, "shell", "input", "keyevent", "3");
                else if (a.equals("back")) res = runAdb("-s", s, "shell", "input", "keyevent", "4");
                else if (a.equals("vol_up")) res = runAdb("-s", s, "shell", "input", "keyevent", "24");
                else if (a.equals("vol_down")) res = runAdb("-s", s, "shell", "input", "keyevent", "25");
                else if (a.equals("reboot")) res = runAdb("-s", s, "reboot");
                else if (a.equals("speed_up")) {
                    runAdb("-s", s, "shell", "settings", "put", "global", "window_animation_scale", "0.5");
                    runAdb("-s", s, "shell", "settings", "put", "global", "transition_animation_scale", "0.5");
                    res = runAdb("-s", s, "shell", "settings", "put", "global", "animator_duration_scale", "0.5");
                }
                else if (a.equals("recovery")) res = runAdb("-s", s, "reboot", "recovery");
                else if (a.equals("bootloader")) res = runAdb("-s", s, "reboot", "bootloader");
                else if (a.equals("specs")) {
                    String model = runAdb("-s", s, "shell", "getprop", "ro.product.model");
                    String ver = runAdb("-s", s, "shell", "getprop", "ro.build.version.release");
                    String cpu = runAdb("-s", s, "shell", "getprop", "ro.board.platform");
                    String ram = runAdb("-s", s, "shell", "cat", "/proc/meminfo");
                    String ramLine = ram.split("\n")[0];
                    String storage = runAdb("-s", s, "shell", "df", "-h", "/data");
                    res = "📱 الموديل: " + model + "\n🤖 أندرويد: " + ver + "\n⚙️ المعالج: " + cpu + "\n🧠 " + ramLine + "\n💾 المساحة:\n" + storage;
                }
                else if (a.equals("dpi")) res = runAdb("-s", s, "shell", "wm", "density", v);
                else if (a.equals("dpi_reset")) res = runAdb("-s", s, "shell", "wm", "density", "reset");
                else if (a.equals("open_url")) { if (!v.startsWith("http")) v = "https://" + v; res = runAdb("-s", s, "shell", "am", "start", "-a", "android.intent.action.VIEW", "-d", v); }
                else if (a.equals("type_text")) res = runAdb("-s", s, "shell", "input", "text", v.replace(" ", "%s"));
                else if (a.equals("custom_cmd")) { List<String> c = new ArrayList<>(Arrays.asList("-s", s, "shell")); c.addAll(Arrays.asList(v.split(" "))); res = runAdb(c.toArray(new String[0])); }
                else if (a.equals("screenshot")) {
                    String dest = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SmartADB_" + System.currentTimeMillis() + ".png").getAbsolutePath();
                    runAdb("-s", s, "shell", "screencap", "-p", "/sdcard/s_tmp.png");
                    res = runAdb("-s", s, "pull", "/sdcard/s_tmp.png", dest);
                    runAdb("-s", s, "shell", "rm", "/sdcard/s_tmp.png");
                }
                sendResponse(out, "application/json", ("{\"output\":\"" + escapeJson(res) + "\"}").getBytes("UTF-8"));
            } else if (path.equals("/api/packages")) {
                String s = extractJson(body, "serial");
                String res = body.contains("\"system\":true") ? runAdb("-s", s, "shell", "pm", "list", "packages") : runAdb("-s", s, "shell", "pm", "list", "packages", "-3");
                StringBuilder json = new StringBuilder("{\"packages\":["); boolean first = true;
                for (String l : res.split("\n")) if (l.startsWith("package:")) { if (!first) json.append(","); json.append("\"").append(l.substring(8).trim()).append("\""); first = false; }
                sendResponse(out, "application/json", json.append("]}").toString().getBytes("UTF-8"));
            } else if (path.equals("/api/uninstall")) {
                sendResponse(out, "application/json", ("{\"output\":\"" + escapeJson(runAdb("-s", extractJson(body, "serial"), "shell", "pm", "uninstall", "-k", "--user", "0", extractJson(body, "package"))) + "\"}").getBytes("UTF-8"));
            }
            client.close();
        } catch (Exception ignored) {}
    }

    private void sendResponse(OutputStream out, String ct, byte[] data) throws IOException {
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: " + ct + "\r\nContent-Length: " + data.length + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
        out.write(data); out.flush();
    }

    @Override
    public void onBackPressed() { if (webView.canGoBack()) webView.goBack(); else super.onBackPressed(); }
}
