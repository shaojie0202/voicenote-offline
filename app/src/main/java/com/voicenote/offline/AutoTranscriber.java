package com.voicenote.offline;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;

/**
 * Splits 16 kHz mono float PCM into utterances by silence, detects the spoken language
 * of each utterance (zh-Hans / en), merges consecutive utterances of the same
 * language, and transcribes each run with the matching TinyASR model.
 */
final class AutoTranscriber {

    interface Listener {
        void onProgress(String status, String text);
    }

    private static final int BLOCK = 1600; // 100 ms
    private static final float SILENCE_RMS = 0.008f;
    private static final int MIN_SILENCE_BLOCKS = 2;   // 0.2 s
    private static final int MIN_SENTENCE_BLOCKS = 12;  // 1.2 s
    private static final int MAX_SENTENCE_SAMPLES = 12 * 16000; // 缩短切句，尽早出第一段文字
    private static final int MAX_RUN_SAMPLES = 60 * 16000;

    private final Listener listener;
    private final ArrayList<float[]> pending = new ArrayList<>();
    private final ArrayList<float[]> run = new ArrayList<>();
    private int pendingSamples = 0;
    private int runSamples = 0;
    private int silenceBlocks = 0;
    private int totalSamples = 0;
    private long durationUs = 0;
    private int feedBlocks = 0;
    private String runLang = null;
    private float[] heldPcm = null;
    private String heldLang = null;
    private final StringBuilder out = new StringBuilder();
    private final StringBuilder liveSeg = new StringBuilder();

    AutoTranscriber(Listener listener) {
        this.listener = listener;
    }

    String result() {
        return out.toString().trim();
    }

    void setDurationUs(long durationUs) {
        this.durationUs = durationUs;
    }

    void feed(float[] pcm) throws Exception {
        totalSamples += pcm.length;
        if (++feedBlocks % 50 == 0) {
            listener.onProgress(status(), out.toString() + liveSeg.toString());
        }
        float sum = 0f;
        for (float v : pcm) sum += v * v;
        float rms = (float) Math.sqrt(sum / pcm.length);

        if (rms < SILENCE_RMS) {
            silenceBlocks++;
            if (pendingSamples > 0) {
                pending.add(Arrays.copyOf(pcm, pcm.length)); // short in-sentence pause
                pendingSamples += pcm.length;
            }
            if (silenceBlocks >= MIN_SILENCE_BLOCKS
                    && pendingSamples >= MIN_SENTENCE_BLOCKS * BLOCK) {
                sentenceReady();
                silenceBlocks = 0;
            } else if (pendingSamples >= MAX_SENTENCE_SAMPLES) {
                sentenceReady();
            }
        } else {
            silenceBlocks = 0;
            pending.add(Arrays.copyOf(pcm, pcm.length));
            pendingSamples += pcm.length;
            if (pendingSamples >= MAX_SENTENCE_SAMPLES) {
                sentenceReady();
            }
        }
    }

    void finish() throws Exception {
        if (pendingSamples > 0) sentenceReady();
        if (heldPcm != null) {
            consume(heldPcm, heldLang);
            heldPcm = null;
            heldLang = null;
        }
        flushRun();
    }

    private void sentenceReady() throws Exception {
        if (pendingSamples == 0) return;
        float[] sent = new float[pendingSamples];
        int pos = 0;
        for (float[] b : pending) {
            System.arraycopy(b, 0, sent, pos, b.length);
            pos += b.length;
        }
        pending.clear();
        pendingSamples = 0;

        String lang = TinyAsrEngine.nativeDetectLang(sent);
        if (lang == null || lang.isEmpty()) lang = "zh-Hans";

        // 短句语言检测容易误判：暂存 <3 秒的跨语种短句，等下一句确认后再决定归属
        if (heldPcm != null) {
            float[] hPcm = heldPcm;
            String hLang = heldLang;
            heldPcm = null;
            heldLang = null;
            if (runLang != null && lang.equals(runLang) && !hLang.equals(runLang)) {
                hLang = runLang; // 前后都是同一语种，中间短句判错，跟随前后语种
            }
            consume(hPcm, hLang);
        }
        if (sent.length < 3 * 16000 && runLang != null && !lang.equals(runLang)) {
            heldPcm = sent;
            heldLang = lang;
            return;
        }
        consume(sent, lang);
    }

    private void consume(float[] sent, String lang) throws Exception {
        if (runLang == null) {
            runLang = lang;
            run.add(sent);
            runSamples += sent.length;
            return;
        }
        if (lang.equals(runLang) && runSamples + sent.length <= MAX_RUN_SAMPLES) {
            run.add(sent);
            runSamples += sent.length;
            return;
        }
        flushRun();
        runLang = lang;
        run.add(sent);
        runSamples += sent.length;
    }

    private void flushRun() throws Exception {
        if (run.isEmpty() || runLang == null) return;
        final String lang = runLang;
        String err = TinyAsrEngine.nativeFileStart(lang);
        if (err != null) throw new IllegalStateException("启动识别失败：" + err);

        liveSeg.setLength(0);
        int blocks = 0;
        listener.onProgress(status(), out.toString());
        try {
            for (float[] chunk : run) {
                int off = 0;
                while (off < chunk.length) {
                    int len = Math.min(BLOCK, chunk.length - off);
                    float[] piece = (len == chunk.length && off == 0)
                            ? chunk : Arrays.copyOfRange(chunk, off, off + len);
                    off += len;
                    String events = TinyAsrEngine.nativeFilePush(piece);
                    if (events != null) renderWords(events, liveSeg);
                    if (++blocks % 3 == 0) {
                        listener.onProgress(status(), out.toString() + liveSeg.toString());
                    }
                }
            }
            String tail = TinyAsrEngine.nativeFileFinish();
            if (tail != null) renderWords(tail, liveSeg);
        } finally {
            TinyAsrEngine.nativeFileCancel();
        }

        String text = liveSeg.toString();
        if (out.length() > 0 && !text.isEmpty()) {
            char last = out.charAt(out.length() - 1);
            if (last != '\n') out.append("\n\n");
        }
        out.append(text);
        liveSeg.setLength(0);
        listener.onProgress(status(), out.toString());

        run.clear();
        runSamples = 0;
        runLang = null;
    }

    private String status() {
        int sec = totalSamples / 16000;
        String pct = "";
        if (durationUs > 0) {
            int totalSec = (int) (durationUs / 1000000L);
            int p = Math.min(100, (int) (totalSamples * 100L / (totalSec * 16000L)));
            pct = String.format(" / %d分%02d秒（%d%%）", totalSec / 60, totalSec % 60, p);
        }
        return String.format("正在离线识别 · 已处理 %d分%02d秒%s · 当前语言 %s",
                sec / 60, sec % 60, pct, langName(runLang));
    }

    static String langName(String lang) {
        if (lang == null) return "—";
        if (lang.startsWith("en")) return "English";
        if (lang.startsWith("zh")) return "普通话";
        return lang;
    }

    /** Renders TinyASR word events following the official join rule. */
    static void renderWords(String json, StringBuilder out) {
        try {
            JSONArray arr = new JSONArray(json);
            renderWords(arr, out);
        } catch (Exception ignored) {
        }
    }

    static void renderWords(JSONArray arr, StringBuilder out) {
        for (int i = 0; i < arr.length(); i++) {
            Object item = arr.opt(i);
            if (item instanceof JSONArray) {
                renderWords((JSONArray) item, out); // tolerate nested piece arrays
            } else if (item instanceof JSONObject) {
                JSONObject w = (JSONObject) item;
                String text = w.optString("text");
                boolean join = w.optBoolean("join", false);
                if (out.length() > 0 && !join) {
                    char last = out.charAt(out.length() - 1);
                    if (last != '\n' && last != ' ') out.append(' ');
                }
                out.append(text);
            }
        }
    }
}
