package com.watchuu.tgmusic.mtproto;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * One MTProto connection to one datacenter: TCP "intermediate" transport, the
 * authorization key exchange, and the encrypted request/response loop.
 *
 * Any number of threads may {@link #call} at the same time: each request goes out at once and one
 * reader thread hands every answer to the request it belongs to. (Requests used to wait for each
 * other: seven bots that were watched at the same time took seven round trips per look, and a
 * button press held all of them up until the bot had answered it.)
 *
 * The connection closes itself after {@link #IDLE_MS} without a request, so an idle phone keeps
 * nothing open, and a connection a router has silently dropped is not used for the next request.
 */
public final class MtSession {

    public static final int LAYER = 236;

    /** Where the key material of a datacenter is kept between runs. */
    public interface KeyStore {
        /** @return 256-byte auth key or null */
        byte[] loadKey(int dc);
        void saveKey(int dc, byte[] key);
        void dropKey(int dc);
    }

    public interface Log { void d(String message); }

    public static final class RpcException extends RuntimeException {
        public final int code;
        public final String text;
        public RpcException(int code, String text) {
            super("RPC " + code + " " + text);
            this.code = code;
            this.text = text;
        }
        /** PHONE_MIGRATE_4, FILE_MIGRATE_4, ... -> 4, else -1. */
        public int migrateDc() {
            int i = text.lastIndexOf("_MIGRATE_");
            if (i < 0) return -1;
            try { return Integer.parseInt(text.substring(i + 9)); } catch (Exception e) { return -1; }
        }
        /** FLOOD_WAIT_30 -> 30, else -1. */
        public int floodWait() {
            if (!text.startsWith("FLOOD_WAIT_") && !text.startsWith("SLOWMODE_WAIT_")) return -1;
            try { return Integer.parseInt(text.substring(text.lastIndexOf('_') + 1)); } catch (Exception e) { return -1; }
        }
    }

    /** Production datacenters (host list per dc id, tried in order). */
    private static final String[][] DCS = {
            {},
            {"149.154.175.53", "149.154.175.52"},
            {"149.154.167.41", "149.154.167.50", "149.154.167.51"},
            {"149.154.175.100", "149.154.175.102"},
            {"149.154.167.91", "149.154.167.92"},
            {"91.108.56.191", "91.108.56.130", "91.108.56.100"},
    };

    // The two currently valid server RSA keys (PKCS#1 DER, base64), from Telegram's own clients.
    private static final String[] SERVER_KEYS = {
            "MIIBCgKCAQEAyMEdY1aR+sCR3ZSJrtztKTKqigvO/vBfqACJLZtS7QMgCGXJ6XIRyy7mx66W0/sOFa7/1mAZtEoIokDP3ShoqF4fVNb6XeqgQfaUHd8wJpDWHcR2OFwvplUUI1PLTktZ9uW2WE23b+ixNwJjJGwBDJPQEQFBE+vfmH0JP503wr5INS1poWg/j25sIWeYPHYeOrFp/eXaqhISP6G+q2IeTaWTXpwZj4LzXq5YOpk4bYEQ6mvRq7D1aHWfYmlEGepfaYR8Q0YqvvhYtMte3ITnuSJs171+GDqpdKcSwHnd6FudwGO4pcCOj4WcDuXc2CTHgH8gFTNhp/Y8/SpDOhvn9QIDAQAB",
            "MIIBCgKCAQEA6LszBcC1LGzyr992NzE0ieY+BSaOW622Aa9Bd4ZHLl+TuFQ4lo4g5nKaMBwK/BIb9xUfg0Q29/2mgIR6Zr9krM7HjuIcCzFvDtr+L0GQjae9H0pRB2OO62cECs5HKhT5DZ98K33vmWiLowc621dQuwKWSQKjWf50XYFw42h21P2KXUGyp2y/+aEyZ+uVgLLQbRA1dEjSDZ2iGRy12Mk5gpYc397aYp438fsJoHIgJ2lgMv5h7WY9t6N/byY9Nw9p21Og3AoXSL2q/2IJ1WRUhebgAdGVMlV1fkuOQoEzR7EdpqtQD9Cs5+bfo3Nhmcyvk5ftB0WkJ9z6bNZ7yxrP8wIDAQAB",
    };

    /** java.util.Base64 needs API 26; CloudStream runs on API 21+. */
    static byte[] decodeBase64(String s) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int buffer = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=') break;
            int v = alphabet.indexOf(c);
            if (v < 0) continue;
            buffer = (buffer << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buffer >> bits) & 0xff);
            }
        }
        return out.toByteArray();
    }

    /** Test hooks: point the session at a local fake server with its own RSA key. */
    static String testHost;
    static String[][] testAddresses;
    static int testPort;
    static String[] testKeys;

    private final int dc;
    private final KeyStore keys;
    private final Log log;
    private final int apiId;

    private Socket socket;
    private DataInputStream in;
    private OutputStream out;
    private Crypto.AuthKey authKey;
    private long salt;
    private long sessionId;
    private int seqNo;
    private long lastMsgId;
    private volatile long timeOffsetMs;
    private boolean initDone;
    private final List<Long> pendingAcks = new ArrayList<>();
    private volatile boolean closed;

    /** Requests on the way, by the id of the message that carries them. Guarded by this. */
    private final java.util.Map<Long, Waiter> pending = new java.util.HashMap<>();
    private volatile long lastUse;
    private volatile long lastData;
    private boolean pinged;
    private boolean unsure;
    private boolean wantUpdates;
    private boolean updatesAsked;
    private volatile Pushes pushes;

    static final long IDLE_MS = 75_000L;
    /** How often the reader looks up from the socket: idle connection, dead connection. */
    private static final int TICK_MS = 1_000;
    /** Nothing at all came for this long although answers are due: ask with a ping, after as long again the connection is dead. */
    private static final long QUIET_MS = 8_000L;
    /** A connection that was idle this long may have been dropped by a router without a word: no answer soon means a new one. */
    private static final long MAYBE_DEAD_MS = 20_000L;
    private static final long FIRST_ANSWER_MS = 3_000L;
    private static final long ANSWER_MS = 60_000L;

    /** Told about every message Telegram sends on its own (a new or edited message). */
    public interface Pushes {
        /** @param userId the chat it belongs to, or 0 when that is not known */
        void pushed(long userId);
    }

    /** One request and, later, its answer. */
    private static final class Waiter {
        final byte[] query;
        /** False: sent and forgotten (a button press); the connection is not kept or doubted because of it. */
        final boolean awaited;
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        volatile Tl.Obj value;
        volatile RpcException error;
        volatile IOException failure;
        int resends;
        Waiter(byte[] query, boolean awaited) { this.query = query; this.awaited = awaited; }
        void fail(IOException e) { failure = e; done.countDown(); }
    }

    public MtSession(int dc, int apiId, KeyStore keys, Log log) {
        if (dc < 1 || dc > 5) throw new IllegalArgumentException("unknown dc " + dc);
        this.dc = dc;
        this.apiId = apiId;
        this.keys = keys;
        this.log = log == null ? m -> { } : log;
    }

    public int dc() { return dc; }

    /** From now on [p] hears about new messages; Telegram is asked to send them on every connection of this session. */
    public synchronized void listen(Pushes p) {
        pushes = p;
        wantUpdates = p != null;
    }

    public void close() {
        closed = true;
        try { Socket s = socket; if (s != null) s.close(); } catch (IOException ignored) { }
        synchronized (this) { drop(new IOException("session closed")); }
    }

    private void closeSocket() {
        try { if (socket != null) socket.close(); } catch (IOException ignored) { }
        socket = null; in = null; out = null;
        initDone = false;
        updatesAsked = false;
        pinged = false;
    }

    /** Closes the connection and lets the requests that were on it start again (or fail) with [why]. */
    private synchronized void drop(IOException why) {
        closeSocket();
        List<Waiter> all = new ArrayList<>(pending.values());
        pending.clear();
        for (Waiter w : all) w.fail(why);
    }

    // ================================================================== transport

    /**
     * Ports tried against one datacentre, in order. Some networks filter 443 to Telegram while 80, 88
     * or 5222 still answer (the same retry Telegram Desktop and MadelineProto do), and the web
     * frontends serve MTProto on 443 too, so they are the last resort.
     */
    private static final int[] PORTS = {443, 80, 88, 5222};
    private static final String[] FALLBACK_HOSTS = {"149.154.167.99", "149.154.175.209", "149.154.170.96"};
    /** The same datacentres over IPv6: many mobile networks reach these when the IPv4 ones are blocked or overloaded. */
    private static final String[] DCS6 = {
            null, "2001:b28:f23d:f001::a", "2001:67c:4e8:f002::a", "2001:b28:f23d:f003::a", "2001:67c:4e8:f004::a", "2001:b28:f23f:f005::a",
    };
    /** Each address gets this long before the next one is tried next to it. */
    private static final long NEXT_ADDRESS_MS = 700L;
    private static final long CONNECT_MS = 15_000L;
    /** No address answered: the next requests do not wait for all of that again for a while. */
    private static final long DOWN_MS = 15_000L;
    private long downUntil;
    /** The address of this connection, and whether it is one of the general ones that may belong to another centre. */
    private String[] address;
    /** The host:port that last worked for a datacentre, tried first next time. */
    private static final java.util.Map<Integer, String> LAST_GOOD = new java.util.concurrent.ConcurrentHashMap<>();

    private void connect() throws IOException {
        closeSocket();
        long now = System.currentTimeMillis();
        if (now < downUntil) throw new IOException("dc" + dc + " cannot be reached at the moment");
        List<String[]> candidates = new ArrayList<>();
        if (testAddresses != null) {
            Collections.addAll(candidates, testAddresses);
        } else if (testHost != null) {
            candidates.add(new String[] {testHost, String.valueOf(testPort)});
        } else {
            String good = LAST_GOOD.get(dc);
            if (good != null) {
                int c = good.lastIndexOf(':');
                String host = good.substring(0, c);
                candidates.add(Arrays.asList(FALLBACK_HOSTS).contains(host) ? new String[] {host, good.substring(c + 1), "general"} : new String[] {host, good.substring(c + 1)});
            }
            candidates.add(new String[] {DCS[dc][0], "443"});
            candidates.add(new String[] {DCS6[dc], "443"});
            for (int port : PORTS) {
                for (String host : DCS[dc]) if (port != 443 || !host.equals(DCS[dc][0])) candidates.add(new String[] {host, String.valueOf(port)});
            }
            for (String host : FALLBACK_HOSTS) candidates.add(new String[] {host, "443", "general"});
        }
        try {
            Socket s = race(candidates);
            s.setSoTimeout(20000);
            s.setTcpNoDelay(true);
            socket = s;
            in = new DataInputStream(new java.io.BufferedInputStream(s.getInputStream(), 65536));
            out = s.getOutputStream();
            out.write(new byte[] {(byte) 0xee, (byte) 0xee, (byte) 0xee, (byte) 0xee});
            out.flush();
            downUntil = 0;
            log.d("connected to dc" + dc + " " + address[0] + ":" + address[1] + " after " + (System.currentTimeMillis() - now) + " ms");
        } catch (IOException e) {
            closeSocket();
            if (testHost == null || testAddresses != null) downUntil = System.currentTimeMillis() + DOWN_MS;
            log.d("dc" + dc + ": no address answered: " + e.getMessage());
            throw e;
        }
    }

    /**
     * The first address that answers. They were tried one after the other, ten seconds for the first and five for each of the
     * others: on a network that blocks some of them a song had been given up long before the right one had its turn.
     */
    private Socket race(List<String[]> candidates) throws IOException {
        final java.util.concurrent.LinkedBlockingQueue<Object[]> answers = new java.util.concurrent.LinkedBlockingQueue<>();
        final java.util.concurrent.atomic.AtomicBoolean decided = new java.util.concurrent.atomic.AtomicBoolean();
        long until = System.currentTimeMillis() + CONNECT_MS;
        IOException last = null;
        int started = 0, failed = 0;
        while (!closed && failed < candidates.size() && System.currentTimeMillis() < until) {
            if (started < candidates.size()) {
                final String[] to = candidates.get(started++);
                Thread t = new Thread(() -> {
                    Socket s = new Socket();
                    try {
                        s.connect(new InetSocketAddress(to[0], Integer.parseInt(to[1])), 10_000);
                        if (decided.compareAndSet(false, true)) answers.add(new Object[] {to, s});
                        else s.close();
                    } catch (Exception e) {
                        try { s.close(); } catch (IOException ignored) { }
                        answers.add(new Object[] {to, e});
                    }
                }, "tg-connect");
                t.setDaemon(true);
                t.start();
            }
            Object[] a;
            try {
                a = answers.poll(started < candidates.size() ? NEXT_ADDRESS_MS : Math.max(1, until - System.currentTimeMillis()), java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (a == null) continue;
            if (a[1] instanceof Socket) { address = (String[]) a[0]; return (Socket) a[1]; }
            failed++;
            Exception e = (Exception) a[1];
            last = e instanceof IOException ? (IOException) e : new IOException(e.toString());
            log.d("dc" + dc + " " + ((String[]) a[0])[0] + ":" + ((String[]) a[0])[1] + " failed: " + e.getMessage());
        }
        // (one that connects after all is closed again; one that did so in this very moment is taken)
        if (!decided.compareAndSet(false, true)) {
            for (Object[] a; (a = answers.poll()) != null; ) if (a[1] instanceof Socket) { address = (String[]) a[0]; return (Socket) a[1]; }
        }
        throw last != null ? last : new IOException("no address for dc" + dc + " answered");
    }

    private void writePacket(byte[] payload) throws IOException {
        byte[] frame = new byte[4 + payload.length];
        int n = payload.length;
        frame[0] = (byte) n; frame[1] = (byte) (n >> 8); frame[2] = (byte) (n >> 16); frame[3] = (byte) (n >> 24);
        System.arraycopy(payload, 0, frame, 4, n);
        out.write(frame);
        out.flush();
    }

    private byte[] readPacket() throws IOException { return readPacket(in, -1); }

    /** [first]: the first byte of the packet when it has already been read, else -1. */
    private static byte[] readPacket(DataInputStream in, int first) throws IOException {
        byte[] hdr = new byte[4];
        if (first < 0) in.readFully(hdr);
        else { hdr[0] = (byte) first; in.readFully(hdr, 1, 3); }
        int n = (hdr[0] & 0xff) | ((hdr[1] & 0xff) << 8) | ((hdr[2] & 0xff) << 16) | ((hdr[3] & 0xff) << 24);
        if (n == 4) {
            byte[] code = new byte[4];
            in.readFully(code);
            int c = (code[0] & 0xff) | ((code[1] & 0xff) << 8) | ((code[2] & 0xff) << 16) | ((code[3] & 0xff) << 24);
            throw new TransportError(c);
        }
        if (n <= 0 || n > 16 * 1024 * 1024) throw new IOException("bad packet length " + n);
        byte[] data = new byte[n];
        in.readFully(data);
        return data;
    }

    /** The server answered with a bare error code instead of a packet (-404: unknown auth key, -429: flood). */
    public static final class TransportError extends IOException {
        public final int code;
        TransportError(int code) { super("transport error " + code); this.code = code; }
    }

    // ================================================================== message ids

    private long newMsgId() {
        long ms = System.currentTimeMillis() + timeOffsetMs;
        long id = ((ms / 1000L) << 32) | (((ms % 1000L) << 32) / 1000L);
        id &= ~3L;
        if (id <= lastMsgId) id = lastMsgId + 4;
        lastMsgId = id;
        return id;
    }

    private int nextSeq(boolean content) {
        int s = seqNo * 2 + (content ? 1 : 0);
        if (content) seqNo++;
        return s;
    }

    // ================================================================== key exchange

    private void exchange() throws IOException {
        log.d("dc" + dc + ": creating authorization key");
        byte[] nonce = Crypto.random(16);
        Tl.Obj res = unencrypted(Tl.obj("req_pq_multi").put("nonce", nonce));
        if (!res.is("resPQ")) throw new IOException("unexpected " + res.name + " for req_pq");
        if (!Arrays.equals(res.bytes("nonce"), nonce)) throw new IOException("req_pq nonce mismatch");
        byte[] serverNonce = res.bytes("server_nonce");
        BigInteger pq = Crypto.big(res.bytes("pq"));
        if (pq.bitLength() > 63) throw new IOException("pq too large");

        Crypto.RsaKey chosen = null;
        List<Object> fps = res.list("server_public_key_fingerprints");
        for (String b64 : (testKeys != null ? testKeys : SERVER_KEYS)) {
            Crypto.RsaKey k = Crypto.parsePkcs1(decodeBase64(b64));
            for (Object fp : fps) if (fp instanceof Long && (Long) fp == k.fingerprint()) chosen = k;
            if (chosen != null) break;
        }
        if (chosen == null) throw new IOException("the server offered no RSA key this app knows");

        BigInteger[] pqf = Crypto.decomposePq(pq);
        byte[] newNonce = Crypto.random(32);
        Tl.Obj inner = Tl.obj("p_q_inner_data_dc")
                .put("pq", res.bytes("pq")).put("p", Crypto.minimal(pqf[0])).put("q", Crypto.minimal(pqf[1]))
                .put("nonce", nonce).put("server_nonce", serverNonce).put("new_nonce", newNonce).put("dc", dc);
        byte[] encrypted = Crypto.rsaPad(Tl.encode(inner), chosen);

        Tl.Obj dh = unencrypted(Tl.obj("req_DH_params")
                .put("nonce", nonce).put("server_nonce", serverNonce)
                .put("p", Crypto.minimal(pqf[0])).put("q", Crypto.minimal(pqf[1]))
                .put("public_key_fingerprint", chosen.fingerprint()).put("encrypted_data", encrypted));
        if (!dh.is("server_DH_params_ok")) throw new IOException("DH params refused: " + dh.name);
        if (!Arrays.equals(dh.bytes("nonce"), nonce) || !Arrays.equals(dh.bytes("server_nonce"), serverNonce)) {
            throw new IOException("DH params nonce mismatch");
        }

        byte[][] tk = Crypto.tempAesKeys(newNonce, serverNonce);
        byte[] answer = Crypto.decryptExchange(dh.bytes("encrypted_answer"), tk[0], tk[1]);
        Tl.Obj sd;
        try {
            sd = new Tl.Reader(answer).readObj();
        } catch (RuntimeException e) {
            throw new IOException("cannot read the server DH answer: " + e.getMessage());
        }
        if (!sd.is("server_DH_inner_data")) throw new IOException("unexpected " + sd.name + " in DH answer");
        if (!Arrays.equals(sd.bytes("nonce"), nonce) || !Arrays.equals(sd.bytes("server_nonce"), serverNonce)) {
            throw new IOException("DH inner nonce mismatch");
        }
        int g = sd.i("g");
        BigInteger p = Crypto.big(sd.bytes("dh_prime"));
        BigInteger ga = Crypto.big(sd.bytes("g_a"));
        Crypto.checkDhPrime(g, p);
        timeOffsetMs = sd.i("server_time") * 1000L - System.currentTimeMillis();

        BigInteger b = Crypto.big(Crypto.random(256));
        BigInteger gb = BigInteger.valueOf(g).modPow(b, p);
        Crypto.checkDhParams(p, BigInteger.valueOf(g), ga, gb);

        Tl.Obj clientInner = Tl.obj("client_DH_inner_data")
                .put("nonce", nonce).put("server_nonce", serverNonce).put("retry_id", 0L).put("g_b", Crypto.minimal(gb));
        byte[] clientEnc = Crypto.encryptExchange(Tl.encode(clientInner), tk[0], tk[1]);
        Tl.Obj gen = unencrypted(Tl.obj("set_client_DH_params")
                .put("nonce", nonce).put("server_nonce", serverNonce).put("encrypted_data", clientEnc));

        byte[] key = Crypto.fixed(ga.modPow(b, p), 256);
        if (!gen.is("dh_gen_ok")) throw new IOException("DH generation failed: " + gen.name);
        byte[] expected = Crypto.slice(Crypto.sha1(Crypto.concat(newNonce, new byte[] {1}, Crypto.slice(Crypto.sha1(key), 0, 8))), 4, 20);
        if (!Arrays.equals(expected, gen.bytes("new_nonce_hash1"))) throw new IOException("DH nonce hash mismatch");

        byte[] saltBytes = Crypto.xor(Crypto.slice(newNonce, 0, 8), Crypto.slice(serverNonce, 0, 8));
        long s = 0;
        for (int i = 0; i < 8; i++) s |= (saltBytes[i] & 0xffL) << (8 * i);
        salt = s;
        authKey = new Crypto.AuthKey(key);
        keys.saveKey(dc, key);
        log.d("dc" + dc + ": authorization key ready");
    }

    /** One plain (unencrypted) request/response, used only by the key exchange. */
    private Tl.Obj unencrypted(Tl.Obj req) throws IOException {
        byte[] body = Tl.encode(req);
        Tl.Writer w = new Tl.Writer();
        w.writeLong(0L);
        w.writeLong(newMsgId());
        w.writeInt(body.length);
        w.writeRaw(body);
        writePacket(w.toByteArray());
        byte[] resp = readPacket();
        Tl.Reader r = new Tl.Reader(resp);
        if (r.readLong() != 0L) throw new IOException("expected an unencrypted answer");
        r.readLong();
        int len = r.readInt();
        if (len < 0 || len > r.remaining()) throw new IOException("bad unencrypted length");
        return new Tl.Reader(resp, r.position(), len).readObj();
    }

    // ================================================================== encrypted calls

    private void ensureReady() throws IOException {
        if (closed) throw new IOException("session closed");
        boolean fresh = socket == null;
        if (fresh) {
            connect();
            initDone = false;
            seqNo = 0;
            pendingAcks.clear();
            sessionId = new java.util.Random(System.nanoTime() ^ Crypto.RNG.nextLong()).nextLong();
        }
        try {
            if (authKey == null) {
                byte[] saved = keys.loadKey(dc);
                if (saved != null && saved.length == 256) {
                    authKey = new Crypto.AuthKey(saved);
                    salt = 0L; // the first bad_server_salt gives the real one
                } else {
                    exchange();
                }
            }
        } catch (IOException | RuntimeException e) {
            closeSocket(); // half an exchange: the next request starts from the beginning
            throw e;
        }
        if (fresh) {
            lastData = lastUse = System.currentTimeMillis();
            final Socket mine = socket;
            final DataInputStream from = in;
            mine.setSoTimeout(TICK_MS);
            Thread t = new Thread(() -> readLoop(mine, from), "tg-dc" + dc);
            t.setDaemon(true);
            t.start();
        }
    }

    /** True once a stored key exists for this datacenter. */
    public synchronized boolean hasKey() {
        return authKey != null || keys.loadKey(dc) != null;
    }

    public synchronized void forgetKey() {
        authKey = null;
        keys.dropKey(dc);
        drop(new IOException("the key was forgotten"));
    }

    private byte[] wrapInit(byte[] query) {
        Tl.Writer w = new Tl.Writer();
        w.writeInt(0xda9b0d0d);          // invokeWithLayer
        w.writeInt(LAYER);
        w.writeInt(0xc1cd5ea9);          // initConnection
        w.writeInt(0);                   // flags
        w.writeInt(apiId);
        w.writeString("Android");
        w.writeString("14");
        w.writeString("1.0");
        w.writeString("en");
        w.writeString("android");
        w.writeString("en");
        w.writeRaw(query);
        return w.toByteArray();
    }

    private void sendEncrypted(long msgId, int seq, byte[] body) throws IOException {
        Tl.Writer w = new Tl.Writer();
        w.writeLong(salt);
        w.writeLong(sessionId);
        w.writeLong(msgId);
        w.writeInt(seq);
        w.writeInt(body.length);
        w.writeRaw(body);
        writePacket(Crypto.encryptMessage(authKey, w.toByteArray()));
    }

    private void flushAcks() throws IOException {
        if (pendingAcks.isEmpty()) return;
        List<Object> ids = new ArrayList<Object>(pendingAcks);
        pendingAcks.clear();
        byte[] body = Tl.encode(Tl.obj("msgs_ack").put("msg_ids", ids));
        sendEncrypted(newMsgId(), nextSeq(false), body);
    }

    /** Sends one request and returns its decoded result; throws {@link RpcException} on RPC errors. */
    public Tl.Obj call(Tl.Obj request) throws IOException {
        return call(Tl.encode(request));
    }

    public Tl.Obj call(byte[] queryBytes) throws IOException {
        IOException failure = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            Waiter w = null;
            try {
                w = send(queryBytes, true);
                if (!w.done.await(ANSWER_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    forget(w);
                    throw new IOException("request timed out");
                }
            } catch (InterruptedException e) {
                if (w != null) forget(w); // nobody waits for this answer any more
                Thread.currentThread().interrupt();
                throw new java.io.InterruptedIOException("stopped");
            } catch (IOException e) {
                log.d("dc" + dc + ": connection problem: " + e.getMessage());
                if (closed) throw e;
                failure = e;
                continue;
            }
            if (w.error != null) throw w.error;
            if (w.failure == null) return w.value;
            failure = w.failure;
            if (closed) throw failure;
        }
        throw failure;
    }

    /** Connects now (when it is not connected already), so the first request does not have to wait for it. */
    public synchronized void open() throws IOException {
        boolean old = socket != null && System.currentTimeMillis() - lastData > MAYBE_DEAD_MS;
        if (old && !busy()) closeSocket(); // idle for a while: a new one now rather than doubts about it later
        ensureReady();
        lastUse = System.currentTimeMillis();
        try { askForUpdates(); } catch (IOException e) { drop(e); throw e; }
    }

    /** Telegram sends new messages by itself only to a connection that has asked for its state once. Guarded by this. */
    private void askForUpdates() throws IOException {
        if (!wantUpdates || updatesAsked) return;
        updatesAsked = true;
        transmit(new Waiter(Tl.encode(Tl.obj("updates.getState")), false));
    }

    /** Sends a request whose answer nobody needs to wait for. */
    public void post(Tl.Obj request) throws IOException { send(Tl.encode(request), false); }

    private Waiter send(byte[] query, boolean awaited) throws IOException {
        Waiter w = new Waiter(query, awaited);
        synchronized (this) {
            ensureReady();
            startOfWork();
            try {
                flushAcks();
                transmit(w);
                askForUpdates();
            } catch (IOException e) {
                pending.values().remove(w);
                drop(e);
                throw e;
            }
        }
        return w;
    }

    /** Before the first request after a pause. Guarded by this. */
    private void startOfWork() {
        if (busy()) return;
        long now = System.currentTimeMillis();
        unsure = now - lastData > MAYBE_DEAD_MS;
        lastData = now;
        pinged = false;
    }

    /** Whether somebody waits for an answer. Guarded by this. */
    private boolean busy() {
        for (Waiter w : pending.values()) if (w.awaited) return true;
        return false;
    }

    private synchronized void forget(Waiter w) { pending.values().remove(w); }

    /** Guarded by this. */
    private void transmit(Waiter w) throws IOException {
        lastUse = System.currentTimeMillis();
        long msgId = newMsgId();
        pending.put(msgId, w);
        sendEncrypted(msgId, nextSeq(true), initDone ? w.query : wrapInit(w.query));
    }

    // ================================================================== reading

    private void readLoop(Socket mine, DataInputStream from) {
        IOException why = new IOException("connection closed");
        long looked = System.currentTimeMillis();
        try {
            while (true) {
                // (a busy account gets something pushed every second: the idle check must not wait for a pause)
                if (System.currentTimeMillis() - looked > 5 * TICK_MS) {
                    looked = System.currentTimeMillis();
                    if (!tick(mine)) return;
                }
                int first;
                try {
                    first = from.read();
                } catch (java.net.SocketTimeoutException e) {
                    if (tick(mine)) continue;
                    return;
                }
                if (first < 0) break;
                mine.setSoTimeout(20_000);
                byte[] packet = readPacket(from, first);
                mine.setSoTimeout(TICK_MS);
                lastData = System.currentTimeMillis();
                received(mine, packet);
            }
        } catch (TransportError e) {
            why = e;
            if (e.code == -404) {
                log.d("dc" + dc + ": server does not know the auth key");
                synchronized (this) {
                    if (socket == mine) {
                        // (a general address may lead to another centre, which cannot know it: the key itself is fine)
                        if (address != null && address.length > 2) { LAST_GOOD.remove(dc); downUntil = System.currentTimeMillis() + DOWN_MS; }
                        else { authKey = null; keys.dropKey(dc); }
                    }
                }
            }
        } catch (IOException e) {
            why = e;
        } catch (RuntimeException e) {
            why = new IOException("bad server packet: " + e.getMessage());
        }
        synchronized (this) { if (socket == mine) drop(why); }
        try { mine.close(); } catch (IOException ignored) { }
    }

    /** Nothing arrived for a while. False when the connection has been given up. */
    private synchronized boolean tick(Socket mine) throws IOException {
        if (socket != mine) return false;
        long now = System.currentTimeMillis();
        if (!busy()) {
            if (now - lastUse < IDLE_MS) { flushAcks(); return true; }
            closeSocket();
            return false;
        }
        if (unsure && now - lastData >= FIRST_ANSWER_MS) throw new IOException("the connection had been dropped");
        if (now - lastData < QUIET_MS) return true;
        if (pinged) throw new IOException("no answer from Telegram");
        pinged = true;
        lastData = now; // the ping gets as long again
        sendEncrypted(newMsgId(), nextSeq(true), Tl.encode(Tl.obj("ping").put("ping_id", now)));
        return true;
    }

    private void received(Socket mine, byte[] packet) throws IOException {
        Crypto.AuthKey k;
        synchronized (this) { if (socket != mine) return; k = authKey; }
        if (k == null) return;
        byte[] plain;
        try {
            plain = Crypto.decryptMessage(k, packet);
        } catch (IllegalStateException e) {
            throw new IOException("bad server packet: " + e.getMessage());
        }
        Tl.Reader r = new Tl.Reader(plain);
        r.readLong();                   // salt
        long sess = r.readLong();
        long serverMsgId = r.readLong();
        int seq = r.readInt();
        int len = r.readInt();
        synchronized (this) {
            pinged = false;
            unsure = false;
            // only now it is known to be the right address
            if (testHost == null && address != null) LAST_GOOD.put(dc, address[0] + ":" + address[1]);
            if (sess != sessionId || len < 0 || len > r.remaining()) return;
            if ((seq & 1) == 1) pendingAcks.add(serverMsgId);
        }
        handle(Crypto.slice(plain, r.position(), r.position() + len), serverMsgId);
        synchronized (this) {
            // the acknowledgements travel with the next request; without one they go by themselves
            if (socket == mine && (!busy() || pendingAcks.size() >= 16)) flushAcks();
        }
    }

    private void handle(byte[] data, long serverMsgId) throws IOException {
        if (data.length < 4) return;
        Tl.Reader r = new Tl.Reader(data);
        int id = r.readInt();
        if (id == 0x73f1f8dc) { // msg_container
            int n = r.readInt();
            for (int i = 0; i < n; i++) {
                long mid = r.readLong();
                int seq = r.readInt();
                int bytes = r.readInt();
                byte[] inner = r.readRaw(bytes);
                if ((seq & 1) == 1) synchronized (this) { pendingAcks.add(mid); }
                handle(inner, mid);
            }
            return;
        }
        if (id == 0xf35c6d01) { // rpc_result
            Waiter w;
            synchronized (this) { w = pending.remove(r.readLong()); }
            if (w == null) return;
            RpcException error = null;
            try {
                Object v = r.readBoxed();
                if (v instanceof Tl.Obj && ((Tl.Obj) v).is("rpc_error")) {
                    Tl.Obj e = (Tl.Obj) v;
                    error = new RpcException(e.i("error_code"), e.str("error_message"));
                } else if (v instanceof Tl.Obj) {
                    w.value = (Tl.Obj) v;
                } else {
                    // Bool / Vector results: wrap so the caller always gets an Obj
                    w.value = Tl.obj("value").put("value", v);
                }
            } catch (RuntimeException e) {
                error = new RpcException(-1, "UNREADABLE_RESPONSE " + e.getMessage());
            }
            if (error == null) synchronized (this) { initDone = true; }
            w.error = error;
            w.done.countDown();
            return;
        }
        Tl.Obj m;
        try {
            m = new Tl.Reader(data).readObj();
        } catch (RuntimeException e) {
            told(0); // an update this build does not understand: whoever waits for a message looks for itself
            return;
        }
        switch (m.name) {
            case "new_session_created":
                synchronized (this) { salt = m.l("server_salt"); }
                break;
            case "bad_server_salt":
                synchronized (this) { salt = m.l("new_server_salt"); }
                again(m.l("bad_msg_id"), "new server salt");
                break;
            case "bad_msg_notification": {
                int code = m.i("error_code");
                synchronized (this) {
                    if (code == 16 || code == 17) {
                        timeOffsetMs = (serverMsgId >> 32) * 1000L - System.currentTimeMillis();
                        lastMsgId = 0;
                    }
                    if (code == 32) seqNo += 64;
                    if (code == 33) seqNo = Math.max(0, seqNo - 16);
                }
                if (code == 16 || code == 17 || code == 32 || code == 33 || code == 48) {
                    again(m.l("bad_msg_id"), "bad_msg_notification " + code);
                } else {
                    Waiter w;
                    synchronized (this) { w = pending.remove(m.l("bad_msg_id")); }
                    if (w != null) w.fail(new IOException("bad_msg_notification " + code));
                }
                break;
            }
            case "pong": case "msgs_ack": case "msg_detailed_info": case "msg_new_detailed_info": case "future_salts":
                break;
            default:
                told(chatOf(m));
                break;
        }
    }

    /** The server refused a message for a reason that is put right by now: the request goes out again. */
    private synchronized void again(long badMsgId, String reason) throws IOException {
        Waiter w = pending.remove(badMsgId);
        if (w == null || socket == null) return;
        if (++w.resends > 5) { w.fail(new IOException("too many resends (" + reason + ")")); return; }
        log.d("dc" + dc + ": resending (" + reason + ")");
        transmit(w);
    }

    private void told(long userId) {
        Pushes p = pushes;
        if (p != null && userId >= 0) p.pushed(userId);
    }

    /** The private chat an update is about; 0 when it may be any, -1 when it is no message at all. */
    private static long chatOf(Tl.Obj u) {
        if (u.is("updateShortMessage")) return u.l("user_id");
        if (u.is("updateShort")) return chatOf(u.obj("update") == null ? Tl.obj("none") : u.obj("update"));
        if (u.is("updateNewMessage") || u.is("updateEditMessage")) {
            Tl.Obj m = u.obj("message");
            Tl.Obj peer = m == null ? null : m.obj("peer_id");
            return peer == null ? 0 : peer.is("peerUser") ? peer.l("user_id") : -1;
        }
        if (u.is("updates") || u.is("updatesCombined")) {
            long found = -1;
            for (Tl.Obj x : u.objs("updates")) {
                long c = chatOf(x);
                if (c < 0) continue;
                if (found >= 0 && found != c) return 0;
                found = c;
            }
            return found;
        }
        return u.is("updatesTooLong") ? 0 : -1;
    }

    /** Server time as the connection sees it, seconds. */
    public long serverTimeSeconds() {
        return (System.currentTimeMillis() + timeOffsetMs) / 1000L;
    }
}
