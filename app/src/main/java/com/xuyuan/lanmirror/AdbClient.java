package com.xuyuan.lanmirror;

import android.content.Context;
import android.content.SharedPreferences;

import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.ASN1Encoding;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.DERBitString;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x509.TBSCertificate;
import org.bouncycastle.asn1.x509.Time;
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import io.github.muntashirakon.adb.AdbConnection;
import io.github.muntashirakon.adb.AdbStream;
import io.github.muntashirakon.adb.PairingConnectionCtx;

/**
 * On-device ADB wireless-debugging client: pairs with Android's own
 * "Wireless debugging" pairing port using the 6-digit code, keeps a stable
 * RSA identity, connects to the wireless debugging port, and opens ADB
 * streams (shell / sync / localabstract). This replaces the Shizuku app.
 *
 * Portions adapted from scrcpy-android (Apache-2.0) and libadb-android.
 */
public final class AdbClient {
    private static final String DEVICE_NAME = "LanMirror";
    private static final String KEY_FILE = "adbkey";
    private static final String CERT_FILE = "adbcert";
    private static final String PREF_NAME = "lanmirror_prefs";
    private static final String PREF_HOST = "adb_host";
    private static final String PREF_PORT = "adb_port";
    private static final long OP_TIMEOUT_MS = 15000L;
    private static final int MAX_EVENTS = 40;
    private static final ArrayDeque<String> EVENTS = new ArrayDeque<>();

    private static volatile AdbClient instance;

    public static AdbClient getInstance(Context ctx) throws Exception {
        AdbClient local = instance;
        if (local != null) return local;
        synchronized (AdbClient.class) {
            if (instance == null) instance = new AdbClient(ctx.getApplicationContext());
            return instance;
        }
    }

    private final PrivateKey privateKey;
    private final Certificate certificate;
    private final Context appContext;
    private final SharedPreferences prefs;
    private volatile AdbConnection connection;
    private volatile AdbConnection connecting;
    private volatile String lastConnectedHost = "";
    private volatile int lastConnectedPort = 0;
    private volatile String lastDropReason = "";
    private volatile String lastLoggedFailure = "";
    private volatile boolean keepAlive = true;
    private boolean monitorStarted;

    private AdbClient(Context ctx) throws Exception {
        appContext = ctx.getApplicationContext();
        prefs = appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        lastConnectedHost = prefs.getString(PREF_HOST, "");
        lastConnectedPort = prefs.getInt(PREF_PORT, 0);
        File keyFile = new File(ctx.getFilesDir(), KEY_FILE);
        File certFile = new File(ctx.getFilesDir(), CERT_FILE);
        KeyPair pair;
        if (keyFile.exists()) {
            try {
                pair = keyPair(loadKey(keyFile));
            } catch (Exception e) {
                pair = generateRsa();
                saveKey(keyFile, pair.getPrivate());
            }
        } else {
            pair = generateRsa();
            saveKey(keyFile, pair.getPrivate());
        }

        privateKey = pair.getPrivate();
        Certificate loaded;
        try {
            loaded = loadCert(certFile);
            verifyKeyPair(privateKey, loaded);
        } catch (Exception e) {
            loaded = selfSignedCert(pair);
            saveCert(certFile, loaded);
        }
        certificate = loaded;
    }

    public synchronized void pairDevice(String host, int port, String code) throws Exception {
        pairDevice(host, port, code, 10000, 15000);
    }

    public synchronized void pairDevice(String host, int port, String code,
                                        int connectTimeoutMs, int ioTimeoutMs) throws Exception {
        validateEndpoint(host, port);
        if (code == null || !code.matches("[0-9]{6}")) {
            throw new IllegalArgumentException("配对码必须是 6 位数字");
        }
        byte[] password = code.getBytes(StandardCharsets.US_ASCII);
        try {
            try (PairingConnectionCtx pairing = new PairingConnectionCtx(
                    host, port, password, privateKey, certificate, DEVICE_NAME,
                    connectTimeoutMs, ioTimeoutMs)) {
                pairing.start();
            }
        } finally {
            Arrays.fill(password, (byte) 0);
        }
    }

    public synchronized void connect(String host, int port) throws Exception {
        connect(host, port, OP_TIMEOUT_MS);
    }

    /**
     * Connects to the wireless-debugging port. If a live connection already
     * exists it is reused instead of being torn down first (a failed reconnect
     * used to leave the app without any ADB connection at all).
     */
    public synchronized void connect(String host, int port, long timeoutMs) throws Exception {
        validateEndpoint(host, port);
        if (isConnected()) {
            logEvent("复用已有连接 " + host + ":" + port);
            return;
        }
        long effectiveTimeout = timeoutMs > 0 ? timeoutMs : OP_TIMEOUT_MS;
        Exception first = null;
        try {
            connectOnce(host, port, effectiveTimeout);
            return;
        } catch (Exception e) {
            first = e;
        }
        if (!"127.0.0.1".equals(host)) {
            try {
                connectOnce("127.0.0.1", port, effectiveTimeout);
                return;
            } catch (Exception e) {
                if (first != null) first.addSuppressed(e);
            }
        }
        String msg = first == null ? "未知错误" : messageOf(first);
        if (!msg.equals(lastLoggedFailure)) {
            lastLoggedFailure = msg;
            logEvent("连接失败 " + host + ":" + port + " → " + msg);
        }
        if (first != null) throw first;
    }

    private void connectOnce(String host, int port, long timeoutMs) throws Exception {
        AdbConnection next = null;
        AdbConnection old = connection;
        try {
            int tcpTimeout = (int) Math.min(10000L, Math.max(800L, timeoutMs));
            next = new AdbConnection.Builder(host, port)
                    .setPrivateKey(privateKey)
                    .setCertificate(certificate)
                    .setConnectTimeout(tcpTimeout)
                    .build();
            connecting = next;
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("ADB 连接已取消");
            }
            if (!next.connect(timeoutMs, TimeUnit.MILLISECONDS)) {
                String err = next.getLastError();
                throw new IOException("ADB 连接超时（" + host + ":" + port + "）"
                        + (err == null ? "" : "：" + err));
            }
            connection = next;
            lastConnectedHost = host;
            lastConnectedPort = port;
            lastDropReason = "";
            lastLoggedFailure = "";
            prefs.edit().putString(PREF_HOST, host).putInt(PREF_PORT, port).apply();
            logEvent("连接成功 " + host + ":" + port);
            ensureMonitor();
            next = null;
            if (old != null && old != connection) closeQuietly(old);
        } catch (Exception e) {
            closeAfterFailure(next, e);
            throw e;
        } finally {
            connecting = null;
        }
    }

    public synchronized void disconnect() throws IOException {
        AdbConnection current = connection;
        connection = null;
        if (current != null) {
            logEvent("主动断开 ADB 连接");
            current.close();
        }
    }

    public boolean isConnected() {
        AdbConnection current = connection;
        return current != null && current.isConnectionEstablished();
    }

    /** Reason why the last connection stopped, for error overlays. */
    public String getConnectionError() {
        AdbConnection current = connection;
        if (current != null && !current.isConnectionEstablished()) {
            String e = current.getLastError();
            if (e != null && !e.isEmpty()) return e;
        }
        return lastDropReason == null ? "" : lastDropReason;
    }

    public boolean hasSavedEndpoint() {
        return lastConnectedPort > 0;
    }

    public int getLastPort() {
        return lastConnectedPort;
    }

    public String getLastHost() {
        return lastConnectedHost == null ? "" : lastConnectedHost;
    }

    public void abort() {
        AdbConnection pending = connecting;
        AdbConnection current = connection;
        closeQuietly(pending);
        if (current != pending) closeQuietly(current);
    }

    /**
     * Reconnects without user interaction: first the last working endpoint,
     * then a loopback scan of the ephemeral wireless-debugging port range
     * (Android picks a new random port whenever wireless debugging restarts).
     */
    public boolean ensureConnected(long budgetMs) {
        if (isConnected()) return true;
        long deadline = System.currentTimeMillis() + Math.max(1500L, budgetMs);
        List<String> hosts = new ArrayList<>();
        if (!lastConnectedHost.isEmpty()) hosts.add(lastConnectedHost);
        String lan = AdbDiscovery.primaryLocalIpv4();
        if (lan != null && !lan.isEmpty() && !hosts.contains(lan)) hosts.add(lan);
        if (!hosts.contains("127.0.0.1")) hosts.add("127.0.0.1");

        int savedPort = lastConnectedPort;
        if (savedPort > 0) {
            for (String h : hosts) {
                if (System.currentTimeMillis() >= deadline) break;
                try {
                    connect(h, savedPort, Math.min(2500L, Math.max(800L, deadline - System.currentTimeMillis())));
                    if (isConnected()) return true;
                } catch (Throwable ignored) {
                }
            }
        }
        long remain = deadline - System.currentTimeMillis();
        if (remain < 800) return isConnected();
        logEvent("扫描本机无线调试端口…");
        List<Integer> ports;
        try {
            ports = LocalPortScanner.scanLoopback(32768, 60999, Math.min(3500L, remain), 8);
        } catch (Throwable t) {
            ports = new ArrayList<>();
        }
        logEvent("扫描到候选端口 " + ports);
        for (int p : ports) {
            if (p == savedPort) continue;
            if (System.currentTimeMillis() >= deadline) break;
            try {
                connect("127.0.0.1", p, 1200L);
                if (isConnected()) return true;
            } catch (Throwable ignored) {
            }
        }
        return isConnected();
    }

    private void ensureMonitor() {
        synchronized (this) {
            if (monitorStarted) return;
            monitorStarted = true;
        }
        Thread t = new Thread(() -> {
            int failures = 0;
            while (true) {
                try {
                    Thread.sleep(1200L);
                } catch (InterruptedException e) {
                    return;
                }
                AdbConnection cur = connection;
                if (cur != null && !cur.isConnectionEstablished()) {
                    String reason = cur.getLastError();
                    if (reason == null || reason.isEmpty()) reason = "连接被关闭";
                    lastDropReason = reason;
                    logEvent("连接中断：" + reason);
                    synchronized (this) {
                        if (connection == cur) connection = null;
                    }
                    closeQuietly(cur);
                    failures = 0;
                }
                if (!keepAlive || isConnected()) {
                    failures = 0;
                    continue;
                }
                int port = lastConnectedPort;
                if (port <= 0) continue;
                failures++;
                if (failures > 3 && failures % 5 == 1) {
                    ensureConnected(5000L);
                    continue;
                }
                String host = lastConnectedHost.isEmpty() ? "127.0.0.1" : lastConnectedHost;
                try {
                    connect(host, port, 2200L);
                    if (isConnected()) {
                        logEvent("自动重连成功 " + host + ":" + port);
                        failures = 0;
                    }
                } catch (Throwable ignored) {
                }
            }
        }, "LanMirror-AdbMonitor");
        t.setDaemon(true);
        t.start();
    }

    private static String messageOf(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        if (m == null || m.isEmpty()) m = t.getClass().getSimpleName();
        return m;
    }

    private static void logEvent(String message) {
        String ts;
        try {
            ts = new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date());
        } catch (Throwable t) {
            ts = "";
        }
        synchronized (EVENTS) {
            EVENTS.addLast(ts + " " + message);
            while (EVENTS.size() > MAX_EVENTS) EVENTS.removeFirst();
        }
    }

    /** Recent ADB lifecycle events (newest last) for /api/status diagnostics. */
    public static String getDiagnostics() {
        synchronized (EVENTS) {
            StringBuilder sb = new StringBuilder();
            for (String e : EVENTS) {
                if (sb.length() > 0) sb.append(" | ");
                sb.append(e);
            }
            return sb.toString();
        }
    }

    private static void closeAfterFailure(AdbConnection candidate, Exception failure) {
        if (candidate == null) return;
        try {
            candidate.close();
        } catch (IOException e) {
            failure.addSuppressed(e);
        }
    }

    private static void closeQuietly(AdbConnection candidate) {
        if (candidate == null) return;
        try {
            candidate.close();
        } catch (IOException ignored) {
        }
    }

    public synchronized AdbStream openAbstract(String name) throws IOException, InterruptedException {
        if (name == null || name.isEmpty() || name.length() > 255 || name.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("invalid abstract socket name");
        }
        return openDestination("localabstract:" + name);
    }

    public synchronized AdbStream openShell(String cmd) throws IOException, InterruptedException {
        if (cmd == null || cmd.isEmpty() || cmd.length() > 4096 || cmd.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("invalid shell command");
        }
        return openDestination("shell:" + cmd);
    }

    public synchronized AdbStream openSync() throws IOException, InterruptedException {
        return openDestination("sync:");
    }

    private AdbStream openDestination(String destination) throws IOException, InterruptedException {
        AdbConnection current = connection;
        if (current == null || !current.isConnectionEstablished()) {
            throw new IOException("ADB 尚未连接");
        }
        return current.open(destination, OP_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    private static KeyPair generateRsa() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048, new SecureRandom());
        return gen.generateKeyPair();
    }

    private static KeyPair keyPair(PrivateKey key) throws Exception {
        if (!(key instanceof RSAPrivateCrtKey)) {
            throw new IOException("stored ADB identity is not an RSA CRT key");
        }
        RSAPrivateCrtKey rsa = (RSAPrivateCrtKey) key;
        if (rsa.getModulus().bitLength() != 2048
                || (!BigInteger.valueOf(3).equals(rsa.getPublicExponent())
                && !BigInteger.valueOf(65537).equals(rsa.getPublicExponent()))) {
            throw new IOException("stored ADB identity has unsupported RSA parameters");
        }
        PublicKey publicKey = KeyFactory.getInstance("RSA").generatePublic(
                new RSAPublicKeySpec(rsa.getModulus(), rsa.getPublicExponent()));
        return new KeyPair(publicKey, key);
    }

    private static PrivateKey loadKey(File f) throws Exception {
        byte[] data = readLimited(f, 16 * 1024);
        try {
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(data));
        } finally {
            Arrays.fill(data, (byte) 0);
        }
    }

    private static Certificate loadCert(File f) throws Exception {
        byte[] data = readLimited(f, 64 * 1024);
        return CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(data));
    }

    private static void atomicWrite(File file, byte[] data) throws IOException {
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.getFD().sync();
        }
        if (!tmp.renameTo(file)) {
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(data);
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static void saveKey(File f, PrivateKey k) throws IOException {
        byte[] data = k.getEncoded();
        try {
            atomicWrite(f, data);
        } finally {
            Arrays.fill(data, (byte) 0);
        }
    }

    private static void saveCert(File f, Certificate c) throws Exception {
        atomicWrite(f, c.getEncoded());
    }

    private static void verifyKeyPair(PrivateKey key, Certificate cert) throws IOException {
        if (!(key instanceof RSAPrivateCrtKey) || !(cert.getPublicKey() instanceof RSAPublicKey)) {
            throw new IOException("stored ADB identity is not an RSA keypair");
        }
        RSAPrivateCrtKey privateRsa = (RSAPrivateCrtKey) key;
        RSAPublicKey publicRsa = (RSAPublicKey) cert.getPublicKey();
        if (!privateRsa.getModulus().equals(publicRsa.getModulus())
                || !privateRsa.getPublicExponent().equals(publicRsa.getPublicExponent())) {
            throw new IOException("stored ADB private key and certificate do not match");
        }
    }

    private static byte[] readLimited(File file, int maxBytes) throws IOException {
        if (!file.isFile()) throw new IOException("not a regular file: " + file);
        try (InputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            for (; ; ) {
                int n = in.read(buf);
                if (n < 0) break;
                if (n == 0) throw new IOException("identity file read made no progress");
                if (total > maxBytes - n) throw new IOException("identity file is too large");
                out.write(buf, 0, n);
                total += n;
            }
            if (total == 0) throw new IOException("identity file is empty");
            return out.toByteArray();
        }
    }

    private static void validateEndpoint(String host, int port) {
        if (host == null || host.isEmpty() || host.length() > 255) {
            throw new IllegalArgumentException("host is invalid");
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)
                    || c == '[' || c == ']') {
                throw new IllegalArgumentException("host is invalid");
            }
        }
        if (port < 1 || port > 65535) throw new IllegalArgumentException("port is invalid");
    }

    private static Certificate selfSignedCert(KeyPair kp) throws Exception {
        long now = System.currentTimeMillis();
        Date notBefore = new Date(now - 60000L);
        Date notAfter = new Date(now + 50L * 365 * 24 * 3600 * 1000L);
        X500Name dn = new X500Name("CN=" + DEVICE_NAME);
        AlgorithmIdentifier sigAlg =
                new AlgorithmIdentifier(PKCSObjectIdentifiers.sha256WithRSAEncryption);

        V3TBSCertificateGenerator g = new V3TBSCertificateGenerator();
        g.setSerialNumber(new ASN1Integer(BigInteger.ONE));
        g.setSignature(sigAlg);
        g.setIssuer(dn);
        g.setSubject(dn);
        g.setStartDate(new Time(notBefore));
        g.setEndDate(new Time(notAfter));
        g.setSubjectPublicKeyInfo(
                SubjectPublicKeyInfo.getInstance(kp.getPublic().getEncoded()));

        TBSCertificate tbs = g.generateTBSCertificate();

        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(kp.getPrivate());
        s.update(tbs.getEncoded(ASN1Encoding.DER));
        byte[] sig = s.sign();

        ASN1EncodableVector v = new ASN1EncodableVector();
        v.add(tbs);
        v.add(sigAlg);
        v.add(new DERBitString(sig));
        byte[] certDer = new DERSequence(v).getEncoded(ASN1Encoding.DER);

        return CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(certDer));
    }
}
