package org.songsync.mobile;

import android.os.Build;
import android.util.LruCache;

/** Uses the device's script transliterators when a Latin reading is available. */
final class LyricReading {
    private final LruCache<String,String> lines = new LruCache<>(128);

    String of(String text) {
        String cached = lines.get(text);
        if (cached != null) return cached;
        String reading = TamilReading.of(text);
        if (reading.isEmpty() && Build.VERSION.SDK_INT >= 29 && supportsScript(text)) {
            reading = DeviceReading.of(text);
        }
        lines.put(text, reading);
        return reading;
    }

    private static boolean supportsScript(String text) {
        boolean supported = false;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            switch (Character.UnicodeScript.of(cp)) {
                case HAN: return false; // The reading depends on the language and the word.
                case GREEK: case CYRILLIC: case HANGUL: case HIRAGANA: case KATAKANA:
                case DEVANAGARI: case BENGALI: case TELUGU: case KANNADA: case MALAYALAM:
                case GUJARATI: case GURMUKHI: case THAI: case HEBREW: case ARABIC:
                    supported = true;
                    break;
                default: break;
            }
        }
        return supported;
    }

    private static final class DeviceReading {
        private static android.icu.text.Transliterator latin;

        static String of(String text) {
            try {
                if (latin == null) latin = android.icu.text.Transliterator.getInstance("Any-Latin");
                String reading = latin.transliterate(text).trim();
                return reading.equals(text.trim()) ? "" : reading;
            } catch (IllegalArgumentException unavailable) {
                return "";
            }
        }
    }
}
