// SPDX-License-Identifier: GPL-3.0-only

package helium314.keyboard.latin.dictionary;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import helium314.keyboard.latin.NgramContext;
import helium314.keyboard.latin.SuggestedWords.SuggestedWordInfo;
import helium314.keyboard.latin.common.ComposedData;
import helium314.keyboard.latin.makedict.WordProperty;
import helium314.keyboard.latin.settings.SettingsValuesForSuggestion;
import helium314.keyboard.latin.turkish.TurkishEngine;
import helium314.keyboard.latin.turkish.TurkishEngine.Candidate;
import helium314.keyboard.latin.utils.Log;

/*
 * Wraps the stock Turkish main dictionary and adds suggestions from Zemberek's morphology:
 * long suffixed words are recognised as valid, missing Turkish letters are restored
 * (gorusuruz -> görüşürüz), and typos inside long words are fixed.
 * Only restored-letter candidates may auto-correct; typo candidates are only suggested.
 */
public class TurkishMorphDictionary extends Dictionary {
    private static final String TAG = TurkishMorphDictionary.class.getSimpleName();

    // Scores are on the native dictionary's scale (about 1,000,000 for a good match),
    // set high enough that morphology results come before the stock ones.
    private static final int SCORE_TYPED_VALID = 2_100_000;
    private static final int SCORE_RESTORED_BEST = 2_000_000;
    private static final int SCORE_RESTORED_OTHER = 1_950_000;
    private static final int SCORE_TYPO = 1_900_000;
    /** time the typo search may take per keystroke */
    private static final long TYPO_BUDGET_NANOS = 40_000_000;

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
        final List<Candidate> candidates = engine.suggest(word, start + TYPO_BUDGET_NANOS);
        final StringBuilder sb = new StringBuilder();
        for (Candidate c : candidates) sb.append(c.word).append('/').append(c.kind).append(' ');
        Log.d(TAG, typed + " -> " + sb + "in " + (System.nanoTime() - start) / 1_000_000 + " ms");
        if (candidates.isEmpty()) return stock;

        final ArrayList<SuggestedWordInfo> result = new ArrayList<>();
        final HashSet<String> seen = new HashSet<>();
        int rank = 0;
        for (Candidate c : candidates) {
            int kindAndFlags = SuggestedWordInfo.KIND_CORRECTION;
            final int score;
            switch (c.kind) {
                case TYPED_VALID:
                    score = SCORE_TYPED_VALID;
                    kindAndFlags |= SuggestedWordInfo.KIND_FLAG_EXACT_MATCH;
                    break;
                case RESTORED_BEST:
                    score = SCORE_RESTORED_BEST;
                    kindAndFlags |= SuggestedWordInfo.KIND_FLAG_APPROPRIATE_FOR_AUTO_CORRECTION;
                    break;
                case RESTORED_OTHER:
                    score = SCORE_RESTORED_OTHER;
                    break;
                default:
                    score = SCORE_TYPO;
                    break;
            }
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
        return engine != null && isLettersOnly(word) && engine.isValid(word.toLowerCase(TurkishEngine.TR));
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
