// SPDX-License-Identifier: GPL-3.0-only

package helium314.keyboard.latin.turkish;

import android.os.SystemClock;
import android.util.LruCache;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.BitSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

import helium314.keyboard.latin.define.DebugFlags;
import helium314.keyboard.latin.utils.Log;
import zemberek.core.turkish.PrimaryPos;
import zemberek.core.turkish.SecondaryPos;
import zemberek.lm.LmVocabulary;
import zemberek.lm.compression.SmoothLm;
import zemberek.morphology.TurkishMorphology;
import zemberek.morphology.analysis.SingleAnalysis;
import zemberek.morphology.lexicon.RootLexicon;
import zemberek.normalization.deasciifier.Deasciifier;

/**
 * Turkish word analysis on top of Zemberek: is a word valid, which real word is meant when
 * Turkish letters are missing, and which valid words are one typo away.
 * Loading takes a second or two, so it happens once, in the background; until then
 * {@link #getIfReady()} returns null and the keyboard works with the stock dictionary only.
 */
public final class TurkishEngine {
    private static final String TAG = TurkishEngine.class.getSimpleName();
    public static final Locale TR = new Locale("tr");

    private static volatile TurkishEngine sInstance;
    private static boolean sLoadStarted;

    public static TurkishEngine getIfReady() {
        return sInstance;
    }

    public static synchronized void warmUp() {
        if (sLoadStarted) return;
        sLoadStarted = true; // also on failure: don't retry on every dictionary reload
        new Thread(() -> {
            try {
                final long start = SystemClock.elapsedRealtime();
                final TurkishEngine engine = new TurkishEngine();
                engine.suggestBlocking("gorusebileceklerimizden", Long.MAX_VALUE, () -> false); // let the runtime warm up
                final Runtime rt = Runtime.getRuntime();
                Log.i(TAG, "loaded in " + (SystemClock.elapsedRealtime() - start) + " ms, heap used "
                        + (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024) + " MB");
                sInstance = engine;
            } catch (Throwable t) {
                Log.e(TAG, "could not load Zemberek, Turkish suggestions stay stock", t);
            }
        }, "TurkishEngine-load").start();
    }

    /** How a candidate was found; decides how much the keyboard may trust it. */
    public enum Kind {
        /** what was typed is itself a valid word */
        TYPED_VALID,
        /** the typed letters with Turkish letters restored, as the deasciifier reads it */
        RESTORED_BEST,
        /** another valid reading with Turkish letters restored */
        RESTORED_OTHER,
        /** one typing mistake away */
        TYPO
    }

    public static final class Candidate {
        public final String word;
        public final Kind kind;
        /** a TYPO that is clear enough to replace the typed word on space */
        public boolean autoCorrect;
        /**
         * a RESTORED_BEST that should replace the typed word although that is valid too,
         * because it is far more common (simdi: şimdi)
         */
        public boolean supersedesTyped;

        public Candidate(String word, Kind kind) {
            this.word = word;
            this.kind = kind;
        }
    }

    private final TurkishMorphology mMorphology;
    private final TurkishMorphology mDiacriticsIgnoringMorphology;
    private final SmoothLm mUnigramLm;
    private final LmVocabulary mVocabulary;
    private final LruCache<String, List<Candidate>> mCache = new LruCache<>(300);
    /** 4-letter sequences seen in real Turkish words, see {@link #isPlausible} */
    private final BitSet mFourGrams = new BitSet(1 << 20);

    /** also accept spoken forms the user types on purpose: yapıcam, gelicem, napıyon */
    private static final boolean USE_INFORMAL = true;

    private TurkishEngine() throws Exception {
        final RootLexicon lexicon = RootLexicon.getDefault();
        // a keyboard looks at single words, so the sentence-level ambiguity model is not needed
        final TurkishMorphology.Builder plain = TurkishMorphology.builder(lexicon)
                .setAmbiguityResolver((sentence, analyses) -> null).disableCache();
        final TurkishMorphology.Builder diacritics = TurkishMorphology.builder(lexicon)
                .setAmbiguityResolver((sentence, analyses) -> null).disableCache()
                .ignoreDiacriticsInAnalysis();
        if (USE_INFORMAL) {
            plain.useInformalAnalysis();
            diacritics.useInformalAnalysis();
        }
        mMorphology = plain.build();
        mDiacriticsIgnoringMorphology = diacritics.build();
        try (InputStream is = TurkishEngine.class.getResourceAsStream("/lm-unigram.slm")) {
            mUnigramLm = SmoothLm.builder(is).build();
        }
        mVocabulary = mUnigramLm.getVocabulary();
        Deasciifier.deasciify("cok guzel"); // loads the pattern table
        // generated by lab/harness/Harness.java (dumpngrams) from Zemberek's 500k-word vocabulary
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                TurkishEngine.class.getResourceAsStream("/turkish-ascii-4grams.txt"), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                final int code = encodeFourGram(line, 0);
                if (code >= 0) mFourGrams.set(code);
            }
        }
    }

    /** 5 bits per symbol: a-z, '^' (word start), '$' (word end); -1 for anything else */
    private static int symbol(char c) {
        if (c >= 'a' && c <= 'z') return c - 'a';
        if (c == '^') return 26;
        if (c == '$') return 27;
        return -1;
    }

    private static int encodeFourGram(CharSequence s, int start) {
        int code = 0;
        for (int i = start; i < start + 4; i++) {
            final int sym = symbol(s.charAt(i));
            if (sym < 0) return -1;
            code = (code << 5) | sym;
        }
        return code;
    }

    private static char fold(char c) {
        switch (c) {
            case 'ç': return 'c';
            case 'ş': return 's';
            case 'ğ': return 'g';
            case 'ı': return 'i';
            case 'ö': return 'o';
            case 'ü': return 'u';
            case 'â': return 'a';
            case 'î': return 'i';
            case 'û': return 'u';
            default: return c;
        }
    }

    /**
     * Cheap pre-check before the grammar: can this string be a Turkish word at all?
     * False if it contains a 4-letter sequence (Turkish letters folded to plain ones)
     * that occurs in no known word. Cuts the grammar checks in the typo search 2.5-5x
     * without losing any test word.
     */
    private boolean isPlausible(String w) {
        final StringBuilder s = new StringBuilder(w.length() + 2).append('^');
        for (int i = 0; i < w.length(); i++) s.append(fold(w.charAt(i)));
        s.append('$');
        for (int i = 0; i + 4 <= s.length(); i++) {
            final int code = encodeFourGram(s, i);
            if (code >= 0 && !mFourGrams.get(code)) return false;
        }
        return true;
    }

    /**
     * Zemberek's lexicon also holds abbreviations (hk, tr, th) and thousands of names, many of
     * them English words (Think, Yeah, Work) or ASCII spellings (Aslinda, Boyle). As a typed word
     * they are almost never meant, and accepting them blocks corrections. So abbreviations never
     * count, and names only when the name itself is common (Türkçe, İstanbul, Ali: then all its
     * forms count, Türkçede, İstanbul'da). Rarer names the user types are learned by HeliBoard.
     */
    private boolean isOrdinaryWord(SingleAnalysis a) {
        if (a.isUnknown() || a.isRuntime()) return false;
        final SecondaryPos pos = a.getDictionaryItem().secondaryPos;
        if (pos == SecondaryPos.Abbreviation) return false;
        if (pos == SecondaryPos.ProperNoun)
            return frequency(a.getDictionaryItem().lemma.toLowerCase(TR)) >= MIN_COMMON_NAME_FREQUENCY;
        return true;
    }

    /** Türkçe -4.2, İstanbul -3.0, Ali -3.5 count; Boyle -5.6, Work -5.9, Aslinda -6.5 don't */
    private static final double MIN_COMMON_NAME_FREQUENCY = -5.0;

    /** @param word lower case (Turkish rules) */
    public boolean isValid(String word) {
        for (SingleAnalysis a : mMorphology.analyze(word)) {
            if (isOrdinaryWord(a)) return true;
        }
        return false;
    }

    /** Valid words that match {@code word} when c/ç, s/ş, g/ğ, i/ı, o/ö, u/ü are treated as equal. */
    private List<String> diacriticForms(String word) {
        final LinkedHashSet<String> forms = new LinkedHashSet<>();
        for (SingleAnalysis a : mDiacriticsIgnoringMorphology.analyze(word)) {
            if (isOrdinaryWord(a)) forms.add(a.surfaceForm().toLowerCase(TR));
        }
        return new ArrayList<>(forms);
    }

    /** log10 of how common the word is in Zemberek's corpus; rare and unseen words get about -6.9 */
    private double frequency(String word) {
        final int index = mVocabulary.indexOf(word);
        return index >= 0 ? mUnigramLm.getUnigramProbability(index) : -10;
    }

    /** the winner of a frequency decision must be at least this common (about 1 in 300,000 words) ... */
    private static final double MIN_DOMINANT_FREQUENCY = -5.5;
    /** ... and at least 30 times as common as the alternative (kelimeler -5.3 vs kelimler -6.9) */
    private static final double MIN_DOMINANCE = 1.5;

    /** {@code a} is so much more common than {@code b} that a person would read it without doubt */
    private boolean dominates(String a, String b) {
        final double fa = frequency(a);
        return fa >= MIN_DOMINANT_FREQUENCY && fa - frequency(b) >= MIN_DOMINANCE;
    }

    // ---- suggestions: instant part on the keyboard's thread, typo search in the background

    /** time the background typo search may take for one word */
    private static final long TYPO_BUDGET_NANOS = 600_000_000L;
    private static volatile Runnable sOnTyposReady;
    private final ExecutorService mTypoExecutor = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "TurkishEngine-typos");
        t.setDaemon(true);
        return t;
    });
    /** the word the user is typing now; searches for older words are dropped */
    private volatile String mLatestTypoRequest;

    /**
     * Called (from a background thread) when typo results for the word being typed are ready,
     * so the suggestion strip can be refreshed. LatinIME sets this.
     */
    public static void setOnTyposReady(Runnable r) {
        sOnTyposReady = r;
    }

    /**
     * Candidates for a typed word, best first, at most 3. Returns at once: if typo fixes are
     * still being searched, only the instant candidates (valid word, Turkish letters restored)
     * are returned, and {@link #setOnTyposReady} fires when the full result is cached.
     * @param word lower case (Turkish rules), letters only
     */
    public List<Candidate> suggest(String word) {
        final List<Candidate> cached = mCache.get(word);
        if (cached != null) return cached;
        final List<Candidate> instant = new ArrayList<>();
        final LinkedHashSet<String> seen = new LinkedHashSet<>();
        addInstant(word, instant, seen);
        if (!needsTypoSearch(word, seen)) {
            mCache.put(word, instant);
            return instant;
        }
        mLatestTypoRequest = word;
        mTypoExecutor.execute(() -> {
            if (!word.equals(mLatestTypoRequest)) return; // user typed on, skip
            final long start = System.nanoTime();
            final List<Candidate> full = suggestBlocking(word, start + TYPO_BUDGET_NANOS,
                    () -> !word.equals(mLatestTypoRequest));
            if (full == null) return; // cancelled
            mCache.put(word, full);
            if (DebugFlags.DEBUG_ENABLED) Log.d(TAG, "typos for " + word + " ready in " + (System.nanoTime() - start) / 1_000_000
                    + " ms after " + mLastChecks + " checks");
            // Refreshing recomputes all languages' suggestions, so only do it when it matters:
            // a fix space would apply, or something to show where there was nothing.
            boolean worthRefresh = instant.isEmpty() && !full.isEmpty();
            for (Candidate c : full) worthRefresh |= c.autoCorrect;
            final Runnable listener = sOnTyposReady;
            if (worthRefresh && listener != null && word.equals(mLatestTypoRequest)) listener.run();
        });
        return instant;
    }

    /** Only the instant candidates (valid word, Turkish letters restored), no typo search. */
    public List<Candidate> suggestInstant(String word) {
        final List<Candidate> result = new ArrayList<>();
        addInstant(word, result, new LinkedHashSet<>());
        return result;
    }

    /**
     * All candidates including typo fixes, computed on the calling thread.
     * @return null if {@code cancelled} became true during the search
     */
    public List<Candidate> suggestBlocking(String word, long deadlineNanos, BooleanSupplier cancelled) {
        final List<Candidate> result = new ArrayList<>();
        final LinkedHashSet<String> seen = new LinkedHashSet<>();
        addInstant(word, result, seen);
        // A typo can also produce another valid word, so look for edits whenever there is room.
        if (needsTypoSearch(word, seen)) {
            final boolean typedIsUnknown = seen.isEmpty();
            final boolean typedIsValid = !result.isEmpty() && result.get(0).kind == Kind.TYPED_VALID;
            // search all edits (it runs in the background): the auto-correct decision needs to
            // know whether a more common word is a little further away
            final TypoResult typos = typoSearch(word, Integer.MAX_VALUE, deadlineNanos, cancelled);
            if (typos == null) return null;
            final boolean clear = typedIsUnknown && isClearTypo(word, typos); // may reorder typos.words
            final String realWordFix = typedIsValid ? realWordFix(word, typos) : null;
            if (realWordFix != null) {
                // okur -> olur: the typed word is valid but a neighbouring key gives a far more common one
                final Candidate fix = new Candidate(realWordFix, Kind.TYPO);
                fix.autoCorrect = true;
                fix.supersedesTyped = true;
                result.clear();
                seen.clear();
                seen.add(word);
                seen.add(realWordFix);
                result.add(fix);
            }
            for (String w : typos.words) {
                if (seen.size() >= 3) break;
                add(result, seen, w, Kind.TYPO);
            }
            if (clear) result.get(0).autoCorrect = true;
        }
        return result.size() > 3 ? new ArrayList<>(result.subList(0, 3)) : result;
    }

    private void addInstant(String word, List<Candidate> result, LinkedHashSet<String> seen) {
        final List<String> forms = diacriticForms(word);
        final String restored = bestRestoredForm(word, forms);
        final boolean typedIsValid = isValid(word);
        // "simdi" is valid (sim+di, "it was wire"), but şimdi is what anyone means:
        // a far more common Turkish-letter reading replaces the typed word
        if (typedIsValid && restored != null && !restored.equals(word) && dominates(restored, word)) {
            final Candidate c = new Candidate(restored, Kind.RESTORED_BEST);
            c.supersedesTyped = true;
            seen.add(restored);
            seen.add(word); // keep the rare reading out of the suggestions, or it would block auto-correct
            result.add(c);
        } else {
            if (typedIsValid) add(result, seen, word, Kind.TYPED_VALID);
            if (restored != null) add(result, seen, restored, Kind.RESTORED_BEST);
        }
        forms.sort(Comparator.comparingDouble(this::frequency).reversed());
        for (String f : forms) add(result, seen, f, Kind.RESTORED_OTHER);
    }

    /**
     * The reading with Turkish letters restored that the user surely means: the deasciifier's
     * guess if it is a valid word; otherwise the only valid reading, or one far more common than
     * the rest (hizlica: hızlıca, which the deasciifier misses). Null if it isn't clear.
     */
    private String bestRestoredForm(String word, List<String> forms) {
        final String guess = Deasciifier.deasciify(word);
        if (forms.contains(guess)) return guess;
        if (forms.isEmpty()) return null;
        final List<String> byFrequency = new ArrayList<>(forms);
        byFrequency.sort(Comparator.comparingDouble(this::frequency).reversed());
        if (byFrequency.size() == 1 || dominates(byFrequency.get(0), byFrequency.get(1))) return byFrequency.get(0);
        return null;
    }

    // ---- question particle: mi / mı / mu / mü follow the vowel of the word before

    /**
     * The question particle in the form vowel harmony asks for after {@code previousWord}
     * (var mi: var mı, gelir mu: gelir mi), or null if {@code word} isn't one or is already right.
     * Covers the inflected forms too (misin, mıydı, müsünüz).
     * @param word lower case (Turkish rules)
     */
    public String harmonizedQuestionParticle(String word, CharSequence previousWord) {
        if (previousWord == null || word.length() < 2 || word.charAt(0) != 'm') return null;
        String previous = previousWord.toString().toLowerCase(TR);
        if (Deasciifier.deasciify(previous).length() == previous.length() && isAscii(previous))
            previous = Deasciifier.deasciify(previous); // "guzel mi": the ü of güzel decides
        final char vowel = harmonyVowel(previous);
        if (vowel == 0 || !isQuestionParticle(mDiacriticsIgnoringMorphology, word)) return null;
        // the particle's forms only have the vowels i/ı/u/ü, all following the same harmony
        final StringBuilder sb = new StringBuilder(word);
        for (int i = 0; i < sb.length(); i++) {
            if ("iıuü".indexOf(sb.charAt(i)) >= 0) sb.setCharAt(i, vowel);
        }
        final String form = sb.toString();
        if (form.equals(word) || !isQuestionParticle(mMorphology, form)) return null;
        return form;
    }

    private static boolean isQuestionParticle(TurkishMorphology morphology, String word) {
        for (SingleAnalysis a : morphology.analyze(word)) {
            if (!a.isUnknown() && a.getDictionaryItem().primaryPos == PrimaryPos.Question) return true;
        }
        return false;
    }

    /** the particle's vowel after a word whose last vowel is a/ı: ı, e/i: i, o/u: u, ö/ü: ü */
    private static char harmonyVowel(String word) {
        for (int i = word.length() - 1; i >= 0; i--) {
            switch (word.charAt(i)) {
                case 'a': case 'ı': return 'ı';
                case 'e': case 'i': return 'i';
                case 'o': case 'u': return 'u';
                case 'ö': case 'ü': return 'ü';
            }
        }
        return 0;
    }

    private static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) > 127) return false;
        return true;
    }

    private static boolean needsTypoSearch(String word, LinkedHashSet<String> seen) {
        return seen.size() < 3 && word.length() >= 4;
    }

    /** a typo fix this cheap is one slip: neighbouring key, swapped keys, or a missed or extra key */
    private static final double MAX_CLEAR_TYPO_COST = 1.3;
    private static final double NEIGHBOUR_KEY_COST = 1.0;
    private static final double FIRST_LETTER_COST = 1.2;
    /** the dearest edit: a key far from the intended one */
    private static final double MAX_TYPO_COST = 1.6;
    /** 0.15: 10 times as common makes up for a slip 0.15 dearer */
    private static final double FREQUENCY_WEIGHT_IN_RANKING = 0.15;
    /** from this length, one slip in an unknown word is almost surely a typo */
    private static final int MIN_CLEAR_TYPO_LENGTH = 7;
    /** shorter words need proof: letters that can't occur together in Turkish (guxel) */
    private static final int MIN_SHORT_CLEAR_TYPO_LENGTH = 4;

    /**
     * Safe to replace the typed (unknown) word on space: the typed word is surely a typo, because
     * it is long, or because it contains a letter sequence that occurs in no Turkish word; and
     * one valid word one slip away is the clear answer, because it is the only one, or because
     * it is far more common than the others (messela: mesela, not messel). That word is moved
     * to the front. Only called when the typed word is neither valid nor valid with Turkish
     * letters restored.
     */
    private boolean isClearTypo(String word, TypoResult typos) {
        if (word.length() < MIN_SHORT_CLEAR_TYPO_LENGTH || typos.words.isEmpty()) return false;
        if (typos.complete < MAX_TYPO_COST) return false; // didn't check every edit
        final List<String> oneSlip = new ArrayList<>();
        for (String w : typos.words) {
            if (typos.cost.get(w) <= MAX_CLEAR_TYPO_COST) oneSlip.add(w);
        }
        if (oneSlip.isEmpty()) return false;
        oneSlip.sort(Comparator.comparingDouble(this::frequency).reversed());
        final String best = oneSlip.get(0);
        final double bestFrequency = frequency(best);
        // one answer, or one far more common than the other one-slip answers (messela: mesela)
        if (oneSlip.size() > 1 && !dominates(best, oneSlip.get(1))) return false;
        // no clearly more common word a bit further away (acwp: not the rare acep when açıp is there)
        for (String w : typos.words) {
            if (!w.equals(best) && frequency(w) > bestFrequency + 0.5) return false;
        }
        // a rare answer is only trusted for long words (the rare long forms Zemberek is for);
        // shorter typos rarely mean a rare word (istoyr: not istor)
        if (word.length() < MIN_RARE_TARGET_LENGTH && bestFrequency < MIN_DOMINANT_FREQUENCY) return false;
        // short words need proof they are typos: letters impossible in Turkish (guxel), or a
        // common answer (gobi: gibi, oyke: öyle)
        if (word.length() < MIN_CLEAR_TYPO_LENGTH && isPlausible(word)
                && bestFrequency < MIN_COMMON_SHORT_TARGET_FREQUENCY) return false;
        typos.words.remove(best);
        typos.words.add(0, best);
        return true;
    }

    /** below this length, an auto-correct target must be reasonably common */
    private static final int MIN_RARE_TARGET_LENGTH = 9;
    /** a short plausible-looking typo is fixed only to a common word (gibi -2.4, öyle -3.7, zaman -3.0) */
    private static final double MIN_COMMON_SHORT_TARGET_FREQUENCY = -4.5;

    /** fixing a valid word is risky, so only for very common targets: olur -3.5, önce -2.9 */
    private static final double MIN_REAL_WORD_FIX_FREQUENCY = -3.6;
    /** ... at least 20 times as common as the typed word (olur vs okur -4.9: 24 times) */
    private static final double MIN_REAL_WORD_FIX_DOMINANCE = 1.3;
    private static final int MAX_REAL_WORD_FIX_LENGTH = 6;
    /** ... and at least 8 times as common as any other neighbouring-key word */
    private static final double MIN_REAL_WORD_FIX_GAP = 0.9;

    /**
     * A typed word that is valid, but surely a slip of a neighbouring key for a very common word
     * (okur: olur, ince: önce). Only short words, one neighbouring key, very common targets.
     */
    private String realWordFix(String word, TypoResult typos) {
        if (word.length() < 3 || word.length() > MAX_REAL_WORD_FIX_LENGTH || typos.complete < MAX_TYPO_COST)
            return null;
        // one neighbouring key, not the first letter (ilan would become olan)
        final List<String> near = new ArrayList<>();
        for (String w : typos.words) {
            if (typos.cost.get(w) <= NEIGHBOUR_KEY_COST) near.add(w);
        }
        if (near.isEmpty()) return null;
        near.sort(Comparator.comparingDouble(this::frequency).reversed());
        final String best = near.get(0);
        final double f = frequency(best);
        if (f < MIN_REAL_WORD_FIX_FREQUENCY || f - frequency(word) < MIN_REAL_WORD_FIX_DOMINANCE) return null;
        // and clearly the one meant: okur is olur (-3.5), not ömür (-4.5); but ever could be
        // eğer (-3.6) or evet (-4.0), so leave that
        if (near.size() > 1 && f - frequency(near.get(1)) < MIN_REAL_WORD_FIX_GAP) return null;
        return best;
    }

    private static void add(List<Candidate> out, LinkedHashSet<String> seen, String word, Kind kind) {
        if (seen.add(word)) out.add(new Candidate(word, kind));
    }

    // Neighbouring letter keys on the phone's QWERTY layout (no Turkish letter keys), from key
    // centres measured on the user's screen, in key widths: the 2nd row starts half a key in,
    // the 3rd (after shift) a full key further; rows are 1.48 key widths apart. Keys touching
    // diagonally (j: u, i above, n below) are 1.56 apart; a and z, 1.78, aren't neighbours.
    private static final Map<Character, String> NEAR = new HashMap<>();
    static {
        final String[] rows = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
        final double[] rowStart = {0.5, 1.0, 2.0};
        final double rowHeight = 1.48;
        final double maxDistance = 1.6;
        for (int r1 = 0; r1 < rows.length; r1++) {
            for (int i1 = 0; i1 < rows[r1].length(); i1++) {
                final StringBuilder near = new StringBuilder();
                for (int r2 = 0; r2 < rows.length; r2++) {
                    for (int i2 = 0; i2 < rows[r2].length(); i2++) {
                        if (r1 == r2 && i1 == i2) continue;
                        final double dx = (rowStart[r2] + i2) - (rowStart[r1] + i1);
                        final double dy = (r2 - r1) * rowHeight;
                        if (Math.sqrt(dx * dx + dy * dy) <= maxDistance) near.append(rows[r2].charAt(i2));
                    }
                }
                NEAR.put(rows[r1].charAt(i1), near.toString());
            }
        }
    }
    private static final String LETTERS = "abcdefghijklmnoprstuvyz";
    /** grammar checks done by the last typo search, for the log */
    private int mLastChecks;

    /**
     * Tries every single edit of the word, cheapest first (neighbouring key < swapped keys <
     * missed/extra key < far-away key), and keeps the ones the grammar accepts.
     * Unlike Zemberek's own spell checker this works for any chain of suffixes.
     * Stops after a cost level once {@code wanted} words are found, or at the deadline.
     */
    private static final class TypoResult {
        /** best first */
        final List<String> words = new ArrayList<>();
        final HashMap<String, Double> cost = new HashMap<>();
        /** every edit up to this cost was checked */
        double complete;
    }

    /** @return null if {@code cancelled} became true */
    private TypoResult typoSearch(String w, int wanted, long deadlineNanos, BooleanSupplier cancelled) {
        final HashMap<String, Double> cost = new HashMap<>();
        // The first letter is rarely wrong, so only a neighbouring key there, a bit dearer (ilarak: olarak)
        final String firstNear = NEAR.containsKey(w.charAt(0)) ? NEAR.get(w.charAt(0)) : "";
        for (char r : firstNear.toCharArray()) cost.merge(r + w.substring(1), FIRST_LETTER_COST, Math::min);
        for (int i = 1; i <= w.length(); i++) {
            for (char r : LETTERS.toCharArray()) // missed key: any letter can be skipped
                cost.merge(w.substring(0, i) + r + w.substring(i), 1.3, Math::min);
            if (i == w.length()) break;
            final char c = w.charAt(i);
            final String near = NEAR.containsKey(c) ? NEAR.get(c) : "";
            for (char r : LETTERS.toCharArray()) {
                if (r != c) cost.merge(w.substring(0, i) + r + w.substring(i + 1), near.indexOf(r) >= 0 ? NEIGHBOUR_KEY_COST : MAX_TYPO_COST, Math::min);
            }
            cost.merge(w.substring(0, i) + w.substring(i + 1), 1.3, Math::min); // extra key
            if (i + 1 < w.length()) // swapped keys
                cost.merge(w.substring(0, i) + w.charAt(i + 1) + c + w.substring(i + 2), 1.2, Math::min);
        }
        final List<Map.Entry<String, Double>> edits = new ArrayList<>(cost.entrySet());
        Collections.sort(edits, Map.Entry.comparingByValue());

        mLastChecks = 0;
        final TypoResult result = new TypoResult();
        final List<String> found = result.words;
        final HashMap<String, Double> score = result.cost;
        double level = 0;
        result.complete = Double.MAX_VALUE;
        for (Map.Entry<String, Double> e : edits) {
            if (e.getValue() > level) { // all cheaper edits are done
                if (found.size() >= wanted) {
                    result.complete = level;
                    break;
                }
                level = e.getValue();
            }
            if (cancelled.getAsBoolean()) return null;
            if (System.nanoTime() > deadlineNanos) {
                if (DebugFlags.DEBUG_ENABLED) Log.d(TAG, "typo search for " + w + " stopped at cost " + level + " after " + mLastChecks + " checks");
                result.complete = Math.nextDown(level);
                break;
            }
            if (!isPlausible(e.getKey())) continue;
            mLastChecks++;
            final List<String> forms = diacriticForms(e.getKey());
            if (forms.isEmpty()) continue;
            final String guess = Deasciifier.deasciify(e.getKey());
            // Prefer the deasciifier's reading when it is a real word (the penalty lifts a
            // neighbouring-key edit above MAX_CLEAR_TYPO_COST). If it isn't (it misses some
            // letters, e.g. leaves "olabilirmis" as is), no reading gets penalised.
            final boolean guessIsValid = forms.contains(guess);
            for (String f : forms) {
                final double c = e.getValue() + (guessIsValid && !f.equals(guess) ? 0.35 : 0);
                if (!score.containsKey(f)) found.add(f);
                score.merge(f, c, Math::min);
            }
        }
        // rank by how big the slip is and how common the word is: a common word one key further
        // away comes before a rare one (ince: önce before imce)
        found.sort(Comparator.comparingDouble(f -> score.get(f) - FREQUENCY_WEIGHT_IN_RANKING * frequency(f)));
        return result;
    }
}
