package enderlink.agent;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import enderlink.hook.Hooks;

/**
 * Host side, while unverified accounts are allowed (ServerAuth turned the server's online mode off): the server
 * then gives every joining player the offline profile of their name, so premium players lose their skin and get a
 * different UUID (and so different player data) than in a verified world. This puts their own UUID and signed skin
 * back.
 *
 * The bridge reports each Login Start that comes through a room tunnel ("login;UUID" event, see
 * native/src/tunnel.cpp) before the server reads it; the lookup starts then. The profile is only fixed when:
 *  - 1.19.3+ (the client sends its UUID): that UUID is not the offline one, and Mojang's profile for it has this
 *    name. Offline launchers send the offline UUID and third-party logins their own server's, so both keep the
 *    offline profile; only a modified client could claim someone else's UUID.
 *  - older versions (no UUID sent): Mojang has an account with this name.
 *  - it is not the host's own account.
 * GameProfile's constructor (Hooks.profileId) then waits up to WAIT_MS for the lookup; a slower answer keeps the
 * offline profile for this login and is used from the next one.
 */
final class ProfileFix implements Hooks.ProfileFixer {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final long WAIT_MS = 3000, KEEP_MS = 10 * 60 * 1000;
    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*\"([0-9a-fA-F-]{32,36})\"");
    private static final Pattern NAME = Pattern.compile("\"name\"\\s*:\\s*\"([A-Za-z0-9_]{1,16})\"");
    /** the "textures" entry of a profile's "properties" (an object without nested braces) */
    private static final Pattern TEXTURES = Pattern.compile("\\{[^{}]*\"name\"\\s*:\\s*\"textures\"[^{}]*\\}");
    private static final Pattern VALUE = Pattern.compile("\"value\"\\s*:\\s*\"([A-Za-z0-9+/=]+)\"");
    private static final Pattern SIGNATURE = Pattern.compile("\"signature\"\\s*:\\s*\"([A-Za-z0-9+/=]+)\"");

    private static final ProfileFix INSTANCE = new ProfileFix();
    private static final ExecutorService POOL = Executors.newCachedThreadPool(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "enderlink-profile");
            t.setDaemon(true);
            return t;
        }
    });

    /** The account a login resolved to. */
    private static final class Account {
        final UUID id;
        final String value, signature;  // signed "textures" property, null if the account has no skin data

        Account(UUID id, String value, String signature) {
            this.id = id;
            this.value = value;
            this.signature = signature;
        }
    }

    private static final class Lookup {
        final String claimed;  // UUID from Login Start (32 hex digits), "" before 1.19.3
        final long started = System.currentTimeMillis();
        final Future<Account> result;
        volatile boolean waited;  // a profile already waited for it: later ones never block

        Lookup(String claimed, Future<Account> result) {
            this.claimed = claimed;
            this.result = result;
        }
    }

    /** lower-case name -> its latest lookup */
    private static final Map<String, Lookup> LOOKUPS = new ConcurrentHashMap<String, Lookup>();
    /** profiles this fixer handed out: lower-case name -> account */
    private static final Map<String, Account> FIXED = new ConcurrentHashMap<String, Account>();

    private ProfileFix() {}

    /** Turns the fix on while the server lets unverified accounts in, off otherwise. */
    static void setActive(boolean on) {
        if (on) {
            if (Hooks.profileFixer == null) Bridge.log("profile fix on: premium players keep their UUID and skin");
            Hooks.profileFixer = INSTANCE;
        } else {
            if (Hooks.profileFixer != null) Bridge.log("profile fix off");
            Hooks.profileFixer = null;
            LOOKUPS.clear();
            FIXED.clear();
        }
    }

    /** A Login Start came through a room tunnel: name, and the client's UUID (32 hex digits) or "". */
    static void login(String name, String claimed) {
        if (Hooks.profileFixer == null || name == null || !name.matches("[A-Za-z0-9_]{1,16}")) return;
        claimed = claimed == null ? "" : claimed.toLowerCase(Locale.ROOT);
        String key = name.toLowerCase(Locale.ROOT);
        Lookup old = LOOKUPS.get(key);
        if (old != null && old.claimed.equals(claimed) && System.currentTimeMillis() - old.started < KEEP_MS
                && (!old.result.isDone() || resultOf(old) != null)) {
            return;  // still running, or answered recently
        }
        final String n = name, c = claimed;
        LOOKUPS.put(key, new Lookup(claimed, POOL.submit(new java.util.concurrent.Callable<Account>() {
            @Override
            public Account call() {
                return resolve(n, c);
            }
        })));
    }

    // ------------------------------------------------------------------ Hooks.ProfileFixer (any thread)

    @Override
    public UUID id(UUID id, String name) {
        if (LOOKUPS.isEmpty() || !id.equals(offlineId(name))) return id;
        String key = name.toLowerCase(Locale.ROOT);
        Lookup l = LOOKUPS.get(key);
        if (l == null || (l.waited && !l.result.isDone())) return id;
        l.waited = true;
        Account a;
        try {
            a = l.result.get(WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (Throwable e) {
            Bridge.log("profile fix: no answer from Mojang in time for " + name + ", keeping the offline profile");
            return id;
        }
        if (a == null) return id;
        FIXED.put(key, a);
        Bridge.log("profile fix: " + name + " joins with their own UUID " + a.id
                + (a.value != null ? " and skin" : " (no skin data)"));
        return a.id;
    }

    @Override
    public String[] textures(UUID id, String name) {
        if (FIXED.isEmpty()) return null;
        Account a = FIXED.get(name.toLowerCase(Locale.ROOT));
        if (a == null || a.value == null || !a.id.equals(id)) return null;
        return new String[]{a.value, a.signature};
    }

    // ------------------------------------------------------------------ lookup

    private static Account resultOf(Lookup l) {
        try {
            return l.result.get();
        } catch (Throwable e) {
            return null;
        }
    }

    private static Account resolve(String name, String claimed) {
        try {
            String hex = claimed;
            if (hex.isEmpty()) {  // before 1.19.3: the account with this name, if any
                String body = get("https://api.mojang.com/users/profiles/minecraft/" + name);
                Matcher m = body == null ? null : ID.matcher(body);
                if (m == null || !m.find()) {
                    Bridge.log("profile fix: no Mojang account named " + name + ", offline profile");
                    return null;
                }
                hex = m.group(1).replace("-", "").toLowerCase(Locale.ROOT);
            } else if (hex.length() != 32 || toUuid(hex).equals(offlineId(name))) {
                Bridge.log("profile fix: " + name + " uses an offline account, offline profile");
                return null;
            }
            UUID id = toUuid(hex);
            if (id.equals(hostId()) || name.equalsIgnoreCase(GameInfo.selfName())) {
                Bridge.log("profile fix: " + name + " has the host's name or UUID, offline profile");
                return null;
            }
            String body = get("https://sessionserver.mojang.com/session/minecraft/profile/" + hex + "?unsigned=false");
            Matcher t = body == null ? null : TEXTURES.matcher(body);
            String tex = t != null && t.find() ? t.group() : "";
            // the profile's own name, not the property's "name" : "textures"
            Matcher nm = body == null ? null : NAME.matcher(body.replace(tex, ""));
            if (nm == null || !nm.find() || !nm.group(1).equalsIgnoreCase(name)) {
                Bridge.log("profile fix: " + hex + " is not Mojang's account " + name + ", offline profile");
                return null;
            }
            Matcher v = VALUE.matcher(tex), sg = SIGNATURE.matcher(tex);
            return v.find() && sg.find() ? new Account(id, v.group(1), sg.group(1)) : new Account(id, null, null);
        } catch (Throwable e) {
            Bridge.log("profile fix: lookup for " + name + " failed: " + e);
            return null;
        }
    }

    /** Response body for 200, null for anything else (204 / 404: no such account). */
    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(2500);
        c.setReadTimeout(2500);
        c.setRequestProperty("User-Agent", "EnderLink");
        try {
            if (c.getResponseCode() != 200) return null;
            InputStream in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            for (int r; (r = in.read(buf)) > 0 && out.size() < 1 << 16; ) out.write(buf, 0, r);
            return new String(out.toByteArray(), UTF8);
        } finally {
            c.disconnect();
        }
    }

    static UUID offlineId(String name) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(UTF8));
    }

    private static UUID toUuid(String hex32) {
        return new UUID(Long.parseUnsignedLong(hex32.substring(0, 16), 16), Long.parseUnsignedLong(hex32.substring(16), 16));
    }

    private static UUID hostId() {
        String s = GameInfo.selfId();
        try {
            return s == null ? null : s.length() == 32 ? toUuid(s) : UUID.fromString(s);
        } catch (Throwable e) {
            return null;
        }
    }
}
