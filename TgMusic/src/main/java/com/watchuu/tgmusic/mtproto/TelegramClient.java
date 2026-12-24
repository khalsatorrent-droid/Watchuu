package com.watchuu.tgmusic.mtproto;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal Telegram user client: login (code and cloud password), resolving a bot by username,
 * sending it a message, waiting for the file it answers with, and downloading that file.
 */
public final class TelegramClient {

    /** Persistent string storage supplied by the host app. */
    public interface Store {
        String get(String key);
        void put(String key, String value); // null removes
    }

    public static final class NeedPassword extends Exception {
        public final String hint;
        public NeedPassword(String hint) { super("two-step password required"); this.hint = hint; }
    }

    public static final class TgError extends Exception {
        public TgError(String message) { super(message); }
    }

    /** A file offered by a bot. */
    public static final class FileInfo {
        public int dc;
        public long id;
        public long accessHash;
        public volatile byte[] fileReference;
        public long size;
        public String mime;
        public String fileName;
        public String title;
        public String performer;
        public int duration;
        public int messageId;
        public String botUsername;
    }

    /** One incoming message from a bot that carries something worth looking at. */
    public static final class BotMessage {
        public int id;
        public String text;
        public FileInfo file;      // null when there is no document
        public List<String> buttons = new ArrayList<>();
        public List<byte[]> buttonData = new ArrayList<>();
        public String markup = "none";                       // constructor of reply_markup
        public List<String> kinds = new ArrayList<>();       // constructor of every button, for the log
        public boolean media;                                // photo / document / anything attached
    }

    private final int apiId;
    private final String apiHash;
    private final Store store;
    private final MtSession.Log log;
    private final Map<Integer, MtSession> sessions = new HashMap<>();
    private final Map<String, Tl.Obj> peers = new java.util.concurrent.ConcurrentHashMap<>();

    private String phone;
    private String phoneCodeHash;

    public TelegramClient(int apiId, String apiHash, Store store, MtSession.Log log) {
        this.apiId = apiId;
        this.apiHash = apiHash;
        this.store = store;
        this.log = log == null ? m -> { } : log;
    }

    // ================================================================== state

    private int homeDc() {
        try { return Integer.parseInt(store.get("tg.home_dc")); } catch (Exception e) { return 2; }
    }

    private void setHomeDc(int dc) { store.put("tg.home_dc", String.valueOf(dc)); }

    public boolean isLoggedIn() { return store.get("tg.user") != null; }

    public String userLabel() { return store.get("tg.user_label"); }

    private final MtSession.KeyStore keyStore = new MtSession.KeyStore() {
        @Override public byte[] loadKey(int dc) { return unhex(store.get("tg.key.dc" + dc)); }
        @Override public void saveKey(int dc, byte[] key) { store.put("tg.key.dc" + dc, hex(key)); }
        @Override public void dropKey(int dc) { store.put("tg.key.dc" + dc, null); store.put("tg.authdc" + dc, null); }
    };

    private synchronized MtSession session(int dc) {
        MtSession s = sessions.get(dc);
        if (s == null) {
            s = new MtSession(dc, apiId, keyStore, log);
            sessions.put(dc, s);
        }
        return s;
    }

    public synchronized void close() {
        for (MtSession s : sessions.values()) s.close();
        sessions.clear();
    }

    /** Forgets this device's login on our side only (the key stays valid on the server until it is logged out). */
    public synchronized void forgetLogin() {
        for (int dc = 1; dc <= 5; dc++) { keyStore.dropKey(dc); }
        store.put("tg.user", null);
        store.put("tg.user_label", null);
        store.put("tg.home_dc", null);
        for (MtSession s : sessions.values()) s.close();
        sessions.clear();
        peers.clear();
    }

    /** Ends the session on Telegram's side, then forgets it here. */
    public void logOut() {
        try { call(Tl.obj("auth.logOut")); } catch (Exception ignored) { }
        forgetLogin();
    }

    // ================================================================== calls

    private Tl.Obj call(Tl.Obj req) throws IOException {
        return session(homeDc()).call(req);
    }

    private Tl.Obj callDc(int dc, Tl.Obj req) throws IOException, TgError {
        if (dc == homeDc()) return call(req);
        for (int attempt = 0; ; attempt++) {
            int signIn = ensureAuthorizedOn(dc);
            try {
                return session(dc).call(req);
            } catch (MtSession.RpcException e) {
                // Telegram forgets the sign-in on a centre that is not the account's own one (after a while without use, for one).
                // It was believed to be there for ever, so from then on no file from that centre could be loaded.
                if (attempt > 0 || e.code != 401 && e.code != 406) throw e;
                log.d("dc" + dc + ": " + e.text + ", signing in there again");
                synchronized (authLock) {
                    if (signIns[dc] == signIn) {
                        store.put("tg.authdc" + dc, null);
                        if (e.text.startsWith("AUTH_KEY_") && !"AUTH_KEY_UNREGISTERED".equals(e.text)) session(dc).forgetKey();
                    }
                }
            }
        }
    }

    private final Object authLock = new Object();
    /** How often each centre was signed in to: several pieces are refused at once, one new sign-in is enough for all of them. */
    private final int[] signIns = new int[6];

    /** Returns which sign-in is in use, see [signIns]. */
    private int ensureAuthorizedOn(int dc) throws IOException, TgError {
        // the player asks for several ranges at once; one export/import at a time, each export is single use
        synchronized (authLock) {
            if ("1".equals(store.get("tg.authdc" + dc)) && session(dc).hasKey()) return signIns[dc];
            for (int attempt = 0; ; attempt++) {
                Tl.Obj exported = call(Tl.obj("auth.exportAuthorization").put("dc_id", dc));
                try {
                    Tl.Obj imported = session(dc).call(Tl.obj("auth.importAuthorization")
                            .put("id", exported.l("id")).put("bytes", exported.bytes("bytes")));
                    if (!imported.is("auth.authorization")) throw new TgError("could not authorize on dc" + dc);
                    store.put("tg.authdc" + dc, "1");
                    return ++signIns[dc];
                } catch (MtSession.RpcException e) {
                    if (attempt < 2 && "AUTH_BYTES_INVALID".equals(e.text)) {
                        log.d("dc" + dc + ": import refused, exporting again");
                        continue;
                    }
                    throw e;
                }
            }
        }
    }

    /** Opens the connection now, so the first request does not have to wait for it. */
    public void warmUp() {
        int files = fileDc;
        if (files > 0 && files != homeDc()) {
            Thread t = new Thread(() -> { try { session(files).open(); } catch (Exception ignored) { } }, "tg-warm");
            t.setDaemon(true);
            t.start();
        }
        MtSession s = session(homeDc());
        s.listen(this::pushed);
        try { s.open(); } catch (Exception e) { log.d("warm up: " + e.getMessage()); }
    }

    /** Where the last file came from: the next one is likely there too. */
    private volatile int fileDc;

    // ================================================================== new messages

    private final Object news = new Object();
    private final Map<Long, Integer> newsOf = new HashMap<>();
    private int newsOfAny;
    private volatile boolean pushSeen;

    private void pushed(long userId) {
        synchronized (news) {
            if (userId == 0) newsOfAny++;
            else {
                pushSeen = true;
                Integer n = newsOf.get(userId);
                newsOf.put(userId, n == null ? 1 : n + 1);
            }
            news.notifyAll();
        }
    }

    /** True once Telegram has told us about a message by itself: looking for new ones is then only a safety net. */
    public boolean hearsNews() { return pushSeen; }

    /** Changes whenever Telegram says that something happened in this chat; read it before looking at the chat. */
    public int newsMark(Tl.Obj peer) {
        synchronized (news) { Integer n = newsOf.get(peer.l("user_id")); return newsOfAny + (n == null ? 0 : n); }
    }

    /** Waits until something happened in this chat since [mark], [ms] at most. */
    public void awaitNews(Tl.Obj peer, int mark, long ms) throws InterruptedException {
        long until = System.currentTimeMillis() + ms;
        synchronized (news) {
            while (newsMark(peer) == mark) {
                long left = until - System.currentTimeMillis();
                if (left <= 0) return;
                news.wait(left);
            }
        }
    }

    // ================================================================== login

    /** Starts a login. Returns a short description of where the code was sent. */
    public synchronized String sendCode(String phoneNumber) throws IOException, TgError {
        this.phone = phoneNumber.trim();
        Tl.Obj req = Tl.obj("auth.sendCode")
                .put("phone_number", phone).put("api_id", apiId).put("api_hash", apiHash)
                .put("settings", Tl.obj("codeSettings"));
        Tl.Obj res;
        for (int hop = 0; ; hop++) {
            try {
                res = session(homeDc()).call(req);
                break;
            } catch (MtSession.RpcException e) {
                int dc = e.migrateDc();
                if (dc > 0 && hop < 3) {
                    log.d("phone belongs to dc" + dc);
                    setHomeDc(dc);
                    continue;
                }
                throw asTgError(e);
            }
        }
        if (res.is("auth.sentCodeSuccess")) {
            finishLogin(res.obj("authorization"));
            return "signed in";
        }
        phoneCodeHash = res.str("phone_code_hash");
        Tl.Obj type = res.obj("type");
        String where = "your Telegram";
        if (type != null) {
            if (type.is("auth.sentCodeTypeApp")) where = "your Telegram app (check the chat \"Telegram\")";
            else if (type.is("auth.sentCodeTypeSms")) where = "SMS";
            else if (type.is("auth.sentCodeTypeCall")) where = "a phone call";
            else where = type.name.replace("auth.sentCodeType", "");
        }
        return "Code sent via " + where;
    }

    /** Completes login with the code; throws {@link NeedPassword} when two-step verification is on. */
    public synchronized void signIn(String code) throws IOException, TgError, NeedPassword {
        if (phoneCodeHash == null || phone == null) throw new TgError("request a code first");
        Tl.Obj res;
        try {
            res = call(Tl.obj("auth.signIn")
                    .put("phone_number", phone).put("phone_code_hash", phoneCodeHash).put("phone_code", code.trim()));
        } catch (MtSession.RpcException e) {
            if (e.text.equals("SESSION_PASSWORD_NEEDED")) {
                Tl.Obj pw = call(Tl.obj("account.getPassword"));
                throw new NeedPassword(pw.str("hint"));
            }
            throw asTgError(e);
        }
        if (res.is("auth.authorizationSignUpRequired")) {
            throw new TgError("this phone number has no Telegram account yet; create one in the Telegram app first");
        }
        finishLogin(res);
    }

    public synchronized void checkPassword(String password) throws IOException, TgError {
        Tl.Obj pw = call(Tl.obj("account.getPassword"));
        Tl.Obj algo = pw.obj("current_algo");
        if (algo == null || !algo.is("passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow")) {
            throw new TgError("this account uses a password scheme this app does not support");
        }
        byte[][] answer;
        try {
            answer = Crypto.srpAnswer(password, pw.bytes("srp_B"), algo.bytes("salt1"), algo.bytes("salt2"),
                    algo.i("g"), algo.bytes("p"));
        } catch (RuntimeException e) {
            throw new TgError("password check failed: " + e.getMessage());
        }
        Tl.Obj check = Tl.obj("inputCheckPasswordSRP").put("srp_id", pw.l("srp_id")).put("A", answer[0]).put("M1", answer[1]);
        try {
            finishLogin(call(Tl.obj("auth.checkPassword").put("password", check)));
        } catch (MtSession.RpcException e) {
            throw asTgError(e);
        }
    }

    private void finishLogin(Tl.Obj authorization) {
        Tl.Obj user = authorization == null ? null : authorization.obj("user");
        String label = "";
        long id = 0;
        if (user != null) {
            id = user.l("id");
            String first = user.str("first_name");
            String uname = user.str("username");
            label = (first == null ? "" : first) + (uname == null ? "" : " @" + uname);
        }
        store.put("tg.user", String.valueOf(id == 0 ? 1 : id));
        store.put("tg.user_label", label.trim().isEmpty() ? "signed in" : label.trim());
        store.put("tg.authdc" + homeDc(), "1");
        phoneCodeHash = null;
        log.d("logged in as " + label);
    }

    private static TgError asTgError(MtSession.RpcException e) {
        int wait = e.floodWait();
        if (wait > 0) return new TgError("Telegram asks you to wait " + wait + " seconds (" + e.text + ")");
        switch (e.text) {
            case "PHONE_NUMBER_INVALID": return new TgError("Telegram does not accept that phone number (use +country code)");
            case "PHONE_CODE_INVALID": return new TgError("That code is wrong");
            case "PHONE_CODE_EXPIRED": return new TgError("That code expired; request a new one");
            case "PASSWORD_HASH_INVALID": return new TgError("Wrong two-step password");
            case "API_ID_INVALID": return new TgError("The API ID / hash pair is not valid (get yours from my.telegram.org)");
            case "AUTH_KEY_UNREGISTERED": return new TgError("Telegram logged this session out; sign in again");
            default: return new TgError(e.text);
        }
    }

    // ================================================================== bots

    /** Resolves a bot username to an InputPeer (cached across runs). */
    public Tl.Obj resolvePeer(String username) throws IOException, TgError {
        String name = username.trim().replace("@", "").replace("https://t.me/", "");
        Tl.Obj cached = peers.get(name.toLowerCase());
        if (cached != null) return cached;
        // one lookup at a time (Telegram limits them strictly), but other requests go on meanwhile
        synchronized (resolveLock) { return lookUpPeer(name); }
    }

    private final Object resolveLock = new Object();

    private Tl.Obj lookUpPeer(String name) throws IOException, TgError {
        Tl.Obj cached = peers.get(name.toLowerCase());
        if (cached != null) return cached;
        String stored = store.get("tg.peer." + name.toLowerCase());
        if (stored != null && stored.contains(":")) {
            String[] p = stored.split(":");
            Tl.Obj peer = Tl.obj("inputPeerUser").put("user_id", Long.parseLong(p[0])).put("access_hash", Long.parseLong(p[1]));
            peers.put(name.toLowerCase(), peer);
            return peer;
        }
        Tl.Obj res;
        try {
            res = call(Tl.obj("contacts.resolveUsername").put("username", name));
        } catch (MtSession.RpcException e) {
            if (e.text.equals("USERNAME_NOT_OCCUPIED") || e.text.equals("USERNAME_INVALID")) {
                throw new TgError("@" + name + " does not exist on Telegram");
            }
            throw asTgError(e);
        }
        // the peer the answer points at; a bot with several usernames may not list this one in "username"
        long wantId = 0;
        Tl.Obj answerPeer = res.obj("peer");
        if (answerPeer != null && answerPeer.is("peerUser")) wantId = answerPeer.l("user_id");
        Tl.Obj found = null;
        for (Tl.Obj u : res.objs("users")) {
            if (!u.is("user")) continue;
            if (wantId != 0 && u.l("id") == wantId) { found = u; break; }
            if (name.equalsIgnoreCase(u.str("username"))) { found = u; break; }
            List<Tl.Obj> extra = u.objs("usernames");
            if (extra != null) for (Tl.Obj x : extra) if (name.equalsIgnoreCase(x.str("username"))) found = u;
            if (found != null) break;
        }
        if (found != null) {
            Tl.Obj peer = Tl.obj("inputPeerUser").put("user_id", found.l("id")).put("access_hash", found.l("access_hash"));
            peers.put(name.toLowerCase(), peer);
            store.put("tg.peer." + name.toLowerCase(), found.l("id") + ":" + found.l("access_hash"));
            return peer;
        }
        log.d("resolve @" + name + ": peer=" + (answerPeer == null ? "none" : answerPeer.name) + " users=" + res.objs("users").size());
        throw new TgError("@" + name + " is not a user or bot");
    }

    private List<Tl.Obj> history(Tl.Obj peer, int limit, int minId) throws IOException, TgError {
        Tl.Obj res;
        try {
            res = call(Tl.obj("messages.getHistory").put("peer", peer)
                    .put("offset_id", 0).put("offset_date", 0).put("add_offset", 0)
                    .put("limit", limit).put("max_id", 0).put("min_id", minId).put("hash", 0L));
        } catch (MtSession.RpcException e) {
            throw asTgError(e);
        }
        List<Tl.Obj> out = new ArrayList<>();
        for (Tl.Obj m : res.objs("messages")) if (m.is("message")) out.add(m);
        return out;
    }

    /** Id of the newest message in the chat, or 0. Call before sending so replies can be told apart. */
    public int latestMessageId(Tl.Obj peer) throws IOException, TgError {
        int top = 0;
        for (Tl.Obj m : history(peer, 1, 0)) top = Math.max(top, m.i("id"));
        return top;
    }

    public int sendText(Tl.Obj peer, String text) throws IOException, TgError {
        try {
            Tl.Obj res = call(Tl.obj("messages.sendMessage").put("peer", peer).put("message", text)
                    .put("random_id", Crypto.big(Crypto.random(8)).longValue()));
            if (res.is("updateShortSentMessage")) return res.i("id");
            for (Tl.Obj u : res.objs("updates")) if (u.is("updateMessageID")) return u.i("id");
            return 0;
        } catch (MtSession.RpcException e) {
            // the connection broke before the answer came, and the second try found the message already there
            if ("RANDOM_ID_DUPLICATE".equals(e.text)) return 0;
            throw asTgError(e);
        }
    }

    /** The id of the newest message sent from here, for when the answer to sending it did not tell. */
    public int newestOwnMessageId(Tl.Obj peer) throws IOException, TgError {
        for (Tl.Obj m : history(peer, 20, 0)) if (m.flag("out")) return m.i("id");
        return 0;
    }

    private final Map<Integer, Boolean> seenMsgs = new java.util.concurrent.ConcurrentHashMap<>();

    private BotMessage parseMessage(Tl.Obj m, String botName) {
        BotMessage bm = new BotMessage();
            bm.id = m.i("id");
            bm.text = m.str("message");
            Tl.Obj media = m.obj("media");
            if (media != null && media.is("messageMediaDocument")) {
                Tl.Obj doc = media.obj("document");
                if (doc != null && doc.is("document")) bm.file = fileOf(doc, bm.id, botName);
            }
            Tl.Obj markup = m.obj("reply_markup");
            bm.media = media != null || m.obj("rich_message") != null;
            if (markup != null) bm.markup = markup.name;
            if (markup != null) {
                for (Tl.Obj row : markup.objs("rows")) {
                    for (Tl.Obj b : row.objs("buttons")) {
                        Tl.Obj kind = b.obj("type");
                        bm.kinds.add(b.name + (kind != null ? "/" + kind.name : ""));
                        // layer 236 keeps the callback data in the button's "type"; older layers on the button itself
                        byte[] data = b.bytes("data");
                        Tl.Obj type = b.obj("type");
                        if (data == null && type != null && type.is("inlineButtonTypeCallback")) data = type.bytes("data");
                        if (data != null) {
                            bm.buttons.add(b.str("text"));
                            bm.buttonData.add(data);
                        }
                    }
                }
            }
        // newer bots send a "rich message" (a picture, text and a grid of buttons laid out as page blocks)
        Tl.Obj rich = m.obj("rich_message");
        if (rich != null) collectRichButtons(rich, bm, 0);
        return bm;
    }

    private static void collectRichButtons(Object node, BotMessage bm, int depth) {
        if (depth > 12) return;
        if (node instanceof List) {
            for (Object o : (List<?>) node) collectRichButtons(o, bm, depth + 1);
            return;
        }
        if (!(node instanceof Tl.Obj)) return;
        Tl.Obj o = (Tl.Obj) node;
        if (o.is("pageBlockButtonRow")) {
            for (Tl.Obj b : o.objs("buttons")) {
                Tl.Obj type = b.obj("type");
                bm.kinds.add("rich/" + (type != null ? type.name : "?"));
                if (type != null && type.is("inlineButtonTypeCallback") && type.bytes("data") != null) {
                    bm.buttons.add(richText(b.get("text")).trim());
                    bm.buttonData.add(type.bytes("data"));
                }
            }
            return;
        }
        for (Object v : o.f.values()) {
            if (v instanceof Tl.Obj || v instanceof List) collectRichButtons(v, bm, depth + 1);
        }
    }

    private static String richText(Object t) {
        if (t instanceof String) return (String) t;
        if (t instanceof List) {
            StringBuilder sb = new StringBuilder();
            for (Object x : (List<?>) t) sb.append(richText(x));
            return sb.toString();
        }
        if (!(t instanceof Tl.Obj)) return "";
        Tl.Obj o = (Tl.Obj) t;
        if (o.has("texts")) return richText(o.get("texts"));
        if (o.get("text") != null) return richText(o.get("text"));
        return "";
    }

    /**
     * Messages fetched by their ids. Bots often send a picture and edit the buttons in a moment later; this
     * returns the messages as they are now, not as an earlier listing saw them.
     */
    public Map<Integer, BotMessage> refetch(List<Integer> ids, String botName) throws IOException, TgError {
        List<Object> wanted = new ArrayList<>();
        for (int id : ids) wanted.add(Tl.obj("inputMessageID").put("id", id));
        Tl.Obj res;
        try {
            res = call(Tl.obj("messages.getMessages").put("id", wanted));
        } catch (MtSession.RpcException e) {
            throw asTgError(e);
        }
        Map<Integer, BotMessage> out = new HashMap<>();
        for (Tl.Obj m : res.objs("messages")) if (m.is("message")) out.put(m.i("id"), parseMessage(m, botName));
        return out;
    }

    /** Up to [limit] messages newer than [afterId], own ones too (without their file), newest first. */
    public List<BotMessage> newerThan(Tl.Obj peer, int afterId, int limit, String botName) throws IOException, TgError {
        List<BotMessage> out = new ArrayList<>();
        for (Tl.Obj m : history(peer, limit, afterId)) {
            if (m.i("id") <= afterId) continue;
            BotMessage bm = parseMessage(m, botName);
            if (m.flag("out")) bm.file = null;
            out.add(bm);
        }
        java.util.Collections.sort(out, (x, y) -> Integer.compare(y.id, x.id));
        return out;
    }

    /** Incoming messages newer than {@code afterId}, oldest first. */
    public List<BotMessage> incomingSince(Tl.Obj peer, int afterId, String botName) throws IOException, TgError {
        List<BotMessage> out = new ArrayList<>();
        for (Tl.Obj m : history(peer, 20, afterId)) {
            if (m.flag("out") || m.i("id") <= afterId) continue;
            BotMessage bm = parseMessage(m, botName);
            Tl.Obj markup = m.obj("reply_markup");
            if (seenMsgs.size() > 2000) seenMsgs.clear();
            if (seenMsgs.put(bm.id, true) == null) {
                log.d("message " + bm.id + ": " + (bm.file != null ? "file" : "text") + ", markup="
                        + (markup == null ? "none" : markup.name) + ", buttons=" + bm.buttons);
            }
            out.add(bm);
        }
        java.util.Collections.sort(out, (a, b) -> Integer.compare(a.id, b.id));
        return out;
    }

    /**
     * One page (up to 100) of the music files in the chat, newest first, starting below {@code offsetId}
     * (0 = from the newest). The page's lowest message id is the next offset; an empty page ends the chat.
     */
    public List<BotMessage> audioPage(Tl.Obj peer, int offsetId, String botName) throws IOException, TgError {
        return audioPage(peer, offsetId, botName, false, 0);
    }

    /**
     * Same, but with {@code documents} true it lists the chat's plain documents instead of its music: a bot's
     * FLAC is often sent as a file without audio tags, which the music filter leaves out. Only messages newer than
     * {@code minId} are listed (0 = all).
     */
    public List<BotMessage> audioPage(Tl.Obj peer, int offsetId, String botName, boolean documents, int minId) throws IOException, TgError {
        Tl.Obj res;
        try {
            res = call(Tl.obj("messages.search").put("peer", peer).put("q", "")
                    .put("filter", Tl.obj(documents ? "inputMessagesFilterDocument" : "inputMessagesFilterMusic"))
                    .put("min_date", 0).put("max_date", 0).put("offset_id", offsetId).put("add_offset", 0)
                    .put("limit", 100).put("max_id", 0).put("min_id", minId).put("hash", 0L));
        } catch (MtSession.RpcException e) {
            throw asTgError(e);
        }
        List<BotMessage> out = new ArrayList<>();
        for (Tl.Obj m : res.objs("messages")) {
            if (!m.is("message")) continue;
            BotMessage bm = new BotMessage();
            bm.id = m.i("id");
            bm.text = m.str("message");
            if (m.flag("out")) { out.add(bm); continue; } // kept only so paging sees its id
            Tl.Obj media = m.obj("media");
            if (media != null && media.is("messageMediaDocument")) {
                Tl.Obj doc = media.obj("document");
                if (doc != null && doc.is("document")) bm.file = fileOf(doc, bm.id, botName);
            }
            out.add(bm);
        }
        java.util.Collections.sort(out, (x, y) -> Integer.compare(y.id, x.id));
        return out;
    }

    private static FileInfo fileOf(Tl.Obj doc, int messageId, String bot) {
        FileInfo f = new FileInfo();
        f.dc = doc.i("dc_id");
        f.id = doc.l("id");
        f.accessHash = doc.l("access_hash");
        f.fileReference = doc.bytes("file_reference");
        f.size = doc.l("size");
        f.mime = doc.str("mime_type");
        f.messageId = messageId;
        f.botUsername = bot;
        for (Tl.Obj a : doc.objs("attributes")) {
            if (a.is("documentAttributeFilename")) f.fileName = a.str("file_name");
            if (a.is("documentAttributeAudio")) {
                f.title = a.str("title");
                f.performer = a.str("performer");
                f.duration = a.i("duration");
            }
        }
        return f;
    }

    /**
     * Presses an inline button. The bot answers with another message; what Telegram answers to the press itself comes
     * only when the bot has confirmed it, often many seconds later or never, so it is not waited for.
     */
    public void pressButton(Tl.Obj peer, int messageId, byte[] data) throws IOException {
        session(homeDc()).post(Tl.obj("messages.getBotCallbackAnswer").put("peer", peer).put("msg_id", messageId).put("data", data));
    }

    // ================================================================== download

    /** Re-reads the message so a stale file reference can be replaced; once for all the pieces that were asked with [stale]. */
    private void refreshReference(FileInfo f, byte[] stale) throws IOException, TgError {
        synchronized (f) {
            if (!java.util.Arrays.equals(stale, f.fileReference)) return;
            readReference(f);
        }
    }

    private void readReference(FileInfo f) throws IOException, TgError {
        List<Object> ids = new ArrayList<Object>();
        ids.add(Tl.obj("inputMessageID").put("id", f.messageId));
        Tl.Obj res = call(Tl.obj("messages.getMessages").put("id", ids));
        for (Tl.Obj m : res.objs("messages")) {
            if (m.i("id") != f.messageId) continue;
            Tl.Obj media = m.obj("media");
            if (media != null && media.is("messageMediaDocument") && media.obj("document") != null) {
                f.fileReference = media.obj("document").bytes("file_reference");
                return;
            }
        }
        throw new TgError("the file is no longer available");
    }

    /**
     * Reads one chunk. {@code offset} must be a multiple of 4096 and the chunk must not cross a
     * 1 MiB boundary; callers use aligned 512 KiB windows.
     */
    public byte[] downloadChunk(FileInfo f, long offset, int limit) throws IOException, TgError {
        for (int attempt = 0; attempt < 3; attempt++) {
            byte[] reference = f.fileReference;
            Tl.Obj loc = Tl.obj("inputDocumentFileLocation").put("id", f.id).put("access_hash", f.accessHash)
                    .put("file_reference", reference).put("thumb_size", "");
            Tl.Obj req = Tl.obj("upload.getFile").put("location", loc).put("offset", offset).put("limit", limit);
            try {
                int dc = f.dc > 0 ? f.dc : homeDc();
                fileDc = dc;
                Tl.Obj res = callDc(dc, req);
                if (!res.is("upload.file")) throw new TgError("unexpected " + res.name);
                byte[] data = res.bytes("bytes");
                return data == null ? new byte[0] : data;
            } catch (MtSession.RpcException e) {
                int migrate = e.migrateDc();
                if (migrate > 0) { f.dc = migrate; continue; }
                if (e.text.startsWith("FILE_REFERENCE")) { refreshReference(f, reference); continue; }
                int wait = e.floodWait();
                if (wait > 0 && wait <= 10) {
                    try { Thread.sleep(wait * 1000L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    continue;
                }
                throw asTgError(e);
            }
        }
        throw new TgError("download failed");
    }

    // ================================================================== helpers

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    static byte[] unhex(String s) {
        if (s == null || s.length() % 2 != 0) return null;
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }
}
