package enderlink.overlay;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import enderlink.hook.Hooks;
import enderlink.overlay.lang.EnUs;
import enderlink.overlay.lang.ZhCn;

/**
 * Translations for the overlay (panel + toasts). Language codes are Minecraft's ({@code en_us}, {@code zh_cn}, ...).
 *
 * <p>Which language: the {@code lang} config key ({@code -javaagent:enderlink.jar=lang=en_us} or
 * {@code ENDERLINK_LANG}), else the game's own language from {@code options.txt} (followed live), else the system
 * locale. A code without its own table falls back to another table of the same language ({@code zh_tw} -> {@code zh_cn}),
 * then to {@code en_us}; a key missing from a table falls back to {@code en_us}.
 *
 * <p>Adding a language: copy {@code lang/EnUs.java}, translate the values, and add one {@link #register} line below.
 *
 * <p>The native bridge sends toast text as {@code "@key"} plus {@code \u001f}-separated arguments; {@link #text}
 * translates that (an argument that itself starts with {@code @} is translated too).
 */
final class I18n {
    static final String FALLBACK = "en_us";
    private static final char SEP = '\u001f';
    private static final Map<String, Map<String, String>> LANGS = new LinkedHashMap<String, Map<String, String>>();

    static {
        register("en_us", EnUs.TABLE);
        register("zh_cn", ZhCn.TABLE);
    }

    private static String current = FALLBACK;
    private static Map<String, String> table = LANGS.get(FALLBACK);
    private static long nextCheck, optionsStamp = -1;
    private static String optionsLang = "";

    private I18n() {
    }

    /** {@code pairs} = key, value, key, value, ... */
    private static void register(String code, String[] pairs) {
        Map<String, String> m = new HashMap<String, String>();
        for (int i = 0; i + 1 < pairs.length; i += 2) m.put(pairs[i], pairs[i + 1]);
        LANGS.put(code, m);
    }

    /** Re-detects the language (cheap; options.txt is checked at most once a second). @return true if it changed */
    static boolean refresh() {
        long now = System.currentTimeMillis();
        if (now < nextCheck) return false;
        nextCheck = now + 1000;
        String want = Hooks.lang;
        if (want == null || want.isEmpty() || want.equalsIgnoreCase("auto")) want = gameLanguage();
        if (want.isEmpty()) want = Locale.getDefault().toString();
        String code = resolve(want);
        if (code.equals(current)) return false;
        current = code;
        table = LANGS.get(code);
        return true;
    }

    static String lang() {
        return current;
    }

    /** Best registered table for a Minecraft / Java locale code. */
    static String resolve(String code) {
        code = code.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (LANGS.containsKey(code)) return code;
        int u = code.indexOf('_');
        String base = u < 0 ? code : code.substring(0, u);
        for (String k : LANGS.keySet()) if (k.startsWith(base + "_")) return k;
        return FALLBACK;
    }

    /** {@code lang:xx_yy} from the game's options.txt (working directory = game directory); "" if unknown. */
    private static String gameLanguage() {
        File f = new File("options.txt");
        long stamp = f.lastModified();  // 0 if missing
        if (stamp == optionsStamp) return optionsLang;
        optionsStamp = stamp;
        optionsLang = "";
        if (stamp == 0) return optionsLang;
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("lang:")) {
                    optionsLang = line.substring(5).trim();
                    break;
                }
            }
        } catch (Exception ignored) {
        } finally {
            try {
                if (r != null) r.close();
            } catch (Exception ignored) {
            }
        }
        return optionsLang;
    }

    /** Translated text with {0}, {1}, ... replaced by args. */
    static String tr(String key, Object... args) {
        String s = table.get(key);
        if (s == null) s = LANGS.get(FALLBACK).get(key);
        if (s == null) s = key;
        if (args.length == 0) return s;
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int close = c == '{' ? s.indexOf('}', i) : -1;
            if (close > i + 1) {
                try {
                    int n = Integer.parseInt(s.substring(i + 1, close));
                    if (n >= 0 && n < args.length) {
                        b.append(args[n]);
                        i = close;
                        continue;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            b.append(c);
        }
        return b.toString();
    }

    /** Text from the native bridge: "@key\u001farg..." is translated, anything else is shown as is. */
    static String text(String coded) {
        if (coded == null || !coded.startsWith("@")) return coded;
        String[] f = split(coded);
        Object[] args = new Object[f.length - 1];
        for (int i = 1; i < f.length; i++) args[i - 1] = f[i].startsWith("@") ? text(f[i]) : f[i];
        return tr(f[0].substring(1), args);
    }

    /** First argument of a coded text (the player name in join / leave / found toasts), or "". */
    static String firstArg(String coded) {
        if (coded == null || !coded.startsWith("@")) return "";
        String[] f = split(coded);
        return f.length > 1 ? f[1] : "";
    }

    private static String[] split(String s) {
        return s.split(String.valueOf(SEP), -1);
    }
}
