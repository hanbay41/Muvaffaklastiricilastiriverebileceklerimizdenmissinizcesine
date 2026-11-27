// SPDX-License-Identifier: GPL-3.0-only

package helium314.keyboard.latin.dictionary;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

import helium314.keyboard.latin.NgramContext;
import helium314.keyboard.latin.SuggestedWords.SuggestedWordInfo;
import helium314.keyboard.latin.common.ComposedData;
import helium314.keyboard.latin.makedict.WordProperty;
import helium314.keyboard.latin.settings.SettingsValuesForSuggestion;
import helium314.keyboard.latin.turkish.TurkishEngine;
import helium314.keyboard.latin.turkish.TurkishEngine.Candidate;
import helium314.keyboard.latin.define.DebugFlags;
import helium314.keyboard.latin.utils.Log;

/*
 * Wraps the stock Turkish main dictionary and adds suggestions from Zemberek's morphology:
 * long suffixed words are recognised as valid, missing Turkish letters are restored
 * (gorusuruz -> görüşürüz), and typos inside long words are fixed.
 * Restored-letter candidates may auto-correct; typo candidates only when the fix is clear
 * (see TurkishEngine#isClearTypo), otherwise they are just suggested.
 */
public class TurkishMorphDictionary extends Dictionary {
    private static final String TAG = TurkishMorphDictionary.class.getSimpleName();

    // Scores are on the native dictionary's scale (about 1,000,000 for a good match),
    // set high enough that morphology results come before the stock ones.
    private static final int SCORE_TYPED_VALID = 2_100_000;
    private static final int SCORE_RESTORED_BEST = 2_000_000;
    private static final int SCORE_RESTORED_OTHER = 1_950_000;
    private static final int SCORE_TYPO = 1_900_000;
    /** restored letters while another language is current: about a good stock match */
    private static final int SCORE_PASSIVE = 900_000;
    /**
     * weightForLocale at or below this means Turkish isn't the language being typed:
     * HeliBoard gives 0.7 to a language whose confidence dropped to 0 (several words not in it),
     * 0.85 to one at confidence 1 (e.g. at the start), 0.925-1 to the current language.
     */
    private static final float TURKISH_NOT_CURRENT_WEIGHT = 0.75f;
    /**
     * At 1 Turkish is clearly the language being typed (or the only one). Below, e.g. at the
     * start of a message, HeliBoard hasn't decided yet: then Turkish candidates are scored like
     * stock ones, so an English correction (realy: really) can still win, and typos aren't
     * auto-corrected into Turkish.
     */
    private static final float TURKISH_CLEARLY_CURRENT_WEIGHT = 0.999f;
    private static final int SCORE_UNDECIDED = 1_000_000;
    private static final int SCORE_UNDECIDED_TYPO = 900_000;

    /**
     * Main dictionaries of the other enabled languages (e.g. English), registered by
     * DictionaryFactory. A word valid in one of them is never auto-corrected into Turkish.
     * Weak, so closed dictionaries drop out.
     */
    private static final Set<Dictionary> sOtherLanguageDicts =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    static void registerOtherLanguageDictionary(Dictionary dictionary) {
        sOtherLanguageDicts.add(dictionary);
    }

    private static boolean isWordInOtherLanguage(String word) {
        synchronized (sOtherLanguageDicts) {
            for (Dictionary d : sOtherLanguageDicts) {
                if (d.isInDictionary(word)) return true;
            }
        }
        return false;
    }

    private final Dictionary mDictionary;

    public TurkishMorphDictionary(Dictionary dictionary) {
        super(dictionary.mDictType, dictionary.mLocale);
        mDictionary = dictionary;
        TurkishEngine.warmUp();
    }

    @Override
    public ArrayList<SuggestedWordInfo> getSuggestions(ComposedData composedData,
                  NgramContext ngramContext, long proximityInfoHandle, SettingsValuesForSuggestion settingsValuesForSuggestion,
                  int sessionId, float weightForLocale, float[] inOutWeightOfLangModelVsSpatialModel) {
        final ArrayList<SuggestedWordInfo> stock = mDictionary.getSuggestions(composedData, ngramContext,
                proximityInfoHandle, settingsValuesForSuggestion, sessionId, weightForLocale, inOutWeightOfLangModelVsSpatialModel);
        final TurkishEngine engine = TurkishEngine.getIfReady();
        final String typed = composedData.mTypedWord;
        if (engine == null || composedData.mIsBatchMode || typed.length() < 2 || !isLettersOnly(typed))
            return stock;

        final long start = System.nanoTime();
        final String word = typed.toLowerCase(TurkishEngine.TR);
        // HeliBoard lowers weightForLocale for a language you're apparently not writing in
        // (0.7 after words that aren't Turkish). Then stay in the background: no typo guesses,
        // no auto-correct, only restored Turkish letters at a score other languages can beat.
        final boolean turkishIsCurrent = weightForLocale > TURKISH_NOT_CURRENT_WEIGHT;
        List<Candidate> candidates = turkishIsCurrent ? engine.suggest(word) : engine.suggestInstant(word);
        // mi / mı / mu / mü after the previous word's vowel (var mi: var mı)
        final String particle = turkishIsCurrent
                ? engine.harmonizedQuestionParticle(word, ngramContext.getNthPrevWord(1)) : null;
        if (particle != null) {
            final Candidate c = new Candidate(particle, TurkishEngine.Kind.RESTORED_BEST);
            c.supersedesTyped = true;
            candidates = Collections.singletonList(c);
        }
        if (candidates.isEmpty()) return stock;
        // e.g. "question" or "playing": keep English words as typed (not the particle: "mi" is
        // in the English list too, but after a Turkish word it is surely Turkish)
        final boolean inOtherLanguage = particle == null
                && (isWordInOtherLanguage(typed) || isWordInOtherLanguage(word));
        final boolean mayAutoCorrect = turkishIsCurrent && !inOtherLanguage;
        final boolean clearlyCurrent = weightForLocale >= TURKISH_CLEARLY_CURRENT_WEIGHT;
        // typed words are logged only in HeliBoard's debug mode (off by default): it is what you type
        if (DebugFlags.DEBUG_ENABLED)
            logCandidates(typed, candidates, weightForLocale, turkishIsCurrent, inOtherLanguage, start);
        if (!turkishIsCurrent) return withRestoredOnly(candidates, stock, weightForLocale);

        final ArrayList<SuggestedWordInfo> result = new ArrayList<>();
        final HashSet<String> seen = new HashSet<>();
        int rank = 0;
        for (Candidate c : candidates) {
            int kindAndFlags = SuggestedWordInfo.KIND_CORRECTION;
            final int score;
            switch (c.kind) {
                case TYPED_VALID:
                    // an English word (valid in Turkish too, per Zemberek) is English's to judge
                    if (inOtherLanguage) continue;
                    score = clearlyCurrent ? SCORE_TYPED_VALID : SCORE_UNDECIDED;
                    kindAndFlags |= SuggestedWordInfo.KIND_FLAG_EXACT_MATCH;
                    break;
                case RESTORED_BEST:
                    score = clearlyCurrent ? SCORE_RESTORED_BEST : SCORE_UNDECIDED;
                    if (mayAutoCorrect) kindAndFlags |= SuggestedWordInfo.KIND_FLAG_APPROPRIATE_FOR_AUTO_CORRECTION;
                    break;
                case RESTORED_OTHER:
                    score = clearlyCurrent ? SCORE_RESTORED_OTHER : SCORE_UNDECIDED_TYPO;
                    break;
                default:
                    score = clearlyCurrent ? SCORE_TYPO : SCORE_UNDECIDED_TYPO;
                    if (c.autoCorrect && mayAutoCorrect && clearlyCurrent)
                        kindAndFlags |= SuggestedWordInfo.KIND_FLAG_APPROPRIATE_FOR_AUTO_CORRECTION;
                    break;
            }
            // the typed word must not stay among the suggestions (e.g. from the stock list),
            // or HeliBoard takes it as valid and won't auto-correct (simdi, okur, mi)
            if (c.supersedesTyped) seen.add(word);
            // keep the engine's order among equal kinds, and respect the language weight
            // when typing in more than one language
            final int weighted = (int) ((score - 1000 * rank++) * weightForLocale);
            result.add(new SuggestedWordInfo(c.word, "", weighted, kindAndFlags, this,
                    SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE));
            seen.add(c.word);
        }
        for (SuggestedWordInfo info : stock) {
            if (!seen.contains(info.mWord.toLowerCase(TurkishEngine.TR))) result.add(info);
        }
        return result;
    }

    private static void logCandidates(String typed, List<Candidate> candidates, float weightForLocale,
            boolean turkishIsCurrent, boolean inOtherLanguage, long startNanos) {
        final StringBuilder sb = new StringBuilder();
        for (Candidate c : candidates) sb.append(c.word).append('/').append(c.kind)
                .append(c.autoCorrect ? "/AUTO" : "").append(c.supersedesTyped ? "/SUPERSEDES " : " ");
        Log.d(TAG, typed + " -> " + sb + "weight " + weightForLocale + " "
                + (turkishIsCurrent ? "" : "(not current language) ")
                + (inOtherLanguage ? "(other language, no auto) " : "")
                + "in " + (System.nanoTime() - startNanos) / 1_000_000 + " ms");
    }

    /** Turkish not current: only the best restored-letter reading, plain suggestion, ranked like a stock word. */
    private ArrayList<SuggestedWordInfo> withRestoredOnly(List<Candidate> candidates,
            ArrayList<SuggestedWordInfo> stock, float weightForLocale) {
        final ArrayList<SuggestedWordInfo> result = new ArrayList<>(stock);
        for (Candidate c : candidates) {
            if (c.kind != TurkishEngine.Kind.RESTORED_BEST) continue;
            boolean known = false;
            for (SuggestedWordInfo info : stock) known |= info.mWord.equalsIgnoreCase(c.word);
            if (!known) result.add(new SuggestedWordInfo(c.word, "", (int) (SCORE_PASSIVE * weightForLocale),
                    SuggestedWordInfo.KIND_CORRECTION, this, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE));
        }
        return result;
    }

    private static boolean isLettersOnly(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isLetter(s.charAt(i))) return false;
        }
        return true;
    }

    @Override
    public boolean isInDictionary(String word) {
        if (mDictionary.isInDictionary(word)) return true;
        final TurkishEngine engine = TurkishEngine.getIfReady();
        if (engine == null || !isLettersOnly(word)) return false;
        // Zemberek accepts many English words (think, yeah, work); if they counted as Turkish,
        // HeliBoard would never notice you switched to English
        if (isWordInOtherLanguage(word)) return false;
        return engine.isValid(word.toLowerCase(TurkishEngine.TR));
    }

    @Override
    public int getFrequency(String word) {
        return mDictionary.getFrequency(word);
    }

    @Override
    public int getMaxFrequencyOfExactMatches(String word) {
        return mDictionary.getMaxFrequencyOfExactMatches(word);
    }

    @Override
    public WordProperty getWordProperty(String word, boolean isBeginningOfSentence) {
        return mDictionary.getWordProperty(word, isBeginningOfSentence);
    }

    @Override
    protected boolean same(char[] word, int length, String typedWord) {
        return mDictionary.same(word, length, typedWord);
    }

    @Override
    public void close() {
        mDictionary.close();
    }

    @Override
    public void onFinishInput() {
        mDictionary.onFinishInput();
    }

    @Override
    public boolean isInitialized() {
        return mDictionary.isInitialized();
    }

    @Override
    public boolean shouldAutoCommit(SuggestedWordInfo candidate) {
        return mDictionary.shouldAutoCommit(candidate);
    }

    @Override
    public boolean isUserSpecific() {
        return mDictionary.isUserSpecific();
    }
}
