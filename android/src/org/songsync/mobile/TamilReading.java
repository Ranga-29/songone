package org.songsync.mobile;

import java.text.Normalizer;

/** A reading aid for Tamil script, kept separate from the optional English translation. */
final class TamilReading {
    private static final String VOWELS = "அஆஇஈஉஊஎஏஐஒஓஔ";
    private static final String[] SOUNDS = {"a","aa","i","ee","u","oo","e","ae","ai","o","oh","au"};
    private static final String LETTERS = "கஙசஞடணதநபமயரலவழளறனஜஷஸஹஶ";
    private static final String[] BASES = {"k","ng","s","ny","d","n","th","n","p","m","y","r","l","v","zh","l","r","n","j","sh","s","h","sh"};
    private static final String MARKS = "ாிீுூெேைொோௌ";
    private static final String[] ENDINGS = {"aa","i","ee","u","oo","e","ae","ai","o","oh","au"};

    static String of(String original) {
        boolean tamil = false;
        for (int i = 0; i < original.length() && !tamil; i++) {
            char c = original.charAt(i);
            tamil = VOWELS.indexOf(c) >= 0 || LETTERS.indexOf(c) >= 0;
        }
        if (!tamil) return "";
        String text = Normalizer.normalize(original, Normalizer.Form.NFC);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int vowel = VOWELS.indexOf(c);
            int consonant = LETTERS.indexOf(c);
            if (vowel >= 0) out.append(SOUNDS[vowel]);
            else if (consonant >= 0) {
                out.append(BASES[consonant]);
                char next = i + 1 < text.length() ? text.charAt(i + 1) : 0;
                if (next == '்') i++;
                else {
                    int mark = MARKS.indexOf(next);
                    if (mark >= 0) { out.append(ENDINGS[mark]); i++; }
                    else out.append('a');
                }
            } else out.append(c == 'ஃ' ? "h" : String.valueOf(c));
        }
        return out.toString();
    }

    private TamilReading() {}
}
