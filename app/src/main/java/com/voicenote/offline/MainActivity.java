package com.voicenote.offline;

import android.app.Activity;
import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;

public class MainActivity extends Activity {

    private static final int SAMPLE_RATE = 16000;
    private static final int REQ_RECORD_AUDIO = 1001;
    private static final int REQ_PICK_AUDIO = 2002;
    private static final String IMPORT_LABEL = "导入音频识别（中/英自动识别）";
    private static final String[] MODEL_FILES = {
            "zh.tzf", "en-es-it-pt.tzf",
            "silero_vad.onnx", "tinypar.tpar", "tinylid.bin"
    };

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView statusText;
    private TextView resultText;
    private ScrollView resultScroll;
    private Button zhButton;
    private Button enButton;
    private Button micButton;
    private Button importButton;
    private Button copyButton;
    private Button clearButton;
    private String micLang = "zh-Hans";

    private boolean modelReady = false;
    private boolean recording = false;
    private boolean importing = false;
    private volatile boolean importCancelled = false;

    private AudioRecord recorder;
    private Thread recordThread;
    private final StringBuilder committed = new StringBuilder();
    private String partial = "";
    private String finalText = "";
    private File modelDir;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        statusText = findViewById(R.id.statusText);
        resultText = findViewById(R.id.resultText);
        resultScroll = findViewById(R.id.resultScroll);
        zhButton = findViewById(R.id.zhButton);
        enButton = findViewById(R.id.enButton);
        micButton = findViewById(R.id.micButton);
        importButton = findViewById(R.id.importButton);
        copyButton = findViewById(R.id.copyButton);
        clearButton = findViewById(R.id.clearButton);

        zhButton.setOnClickListener(v -> {
            micLang = "zh-Hans";
            updateLangButtons();
        });
        enButton.setOnClickListener(v -> {
            micLang = "en";
            updateLangButtons();
        });
        updateLangButtons();

        micButton.setOnClickListener(v -> {
            if (recording) {
                stopRecording();
            } else {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(
                            new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
                    return;
                }
                startRecording();
            }
        });

        importButton.setOnClickListener(v -> {
            if (importing) {
                importCancelled = true;
                statusText.setText("正在取消导入…");
                return;
            }
            if (!modelReady) {
                Toast.makeText(this, "模型尚未就绪，请稍候", Toast.LENGTH_SHORT).show();
                return;
            }
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.setType("audio/*");
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                startActivityForResult(intent, REQ_PICK_AUDIO);
            } catch (Exception e) {
                Toast.makeText(this, "无法打开系统文件选择器", Toast.LENGTH_SHORT).show();
            }
        });

        copyButton.setOnClickListener(v -> {
            if (finalText.isEmpty()) return;
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("声笺识别结果", finalText));
                Toast.makeText(this, "已复制，去任意输入框粘贴即可", Toast.LENGTH_SHORT).show();
            }
        });

        clearButton.setOnClickListener(v -> {
            if (recording || importing) return;
            resetResult();
        });

        prepareModel();
    }

    private void updateLangButtons() {
        boolean zh = "zh-Hans".equals(micLang);
        int white = getResources().getColor(R.color.tinyasr_white);
        int dark = getResources().getColor(R.color.tinyasr_text);
        zhButton.setBackgroundResource(zh ? R.drawable.bg_chip_selected : R.drawable.bg_chip_unselected);
        enButton.setBackgroundResource(zh ? R.drawable.bg_chip_unselected : R.drawable.bg_chip_selected);
        zhButton.setBackgroundTintList(null);
        enButton.setBackgroundTintList(null);
        zhButton.setTextColor(zh ? white : dark);
        enButton.setTextColor(zh ? dark : white);
        zhButton.setEnabled(!recording && !importing);
        enButton.setEnabled(!recording && !importing);
    }

    private void applyStatus(String status) {
        statusText.setText(status);
    }

    private void setMicButtonStyle(boolean listening) {
        micButton.setText(listening ? "结束并识别" : "开始说话");
    }

    private void showResult(String text) {
        if (text == null || text.isEmpty()) {
            resultText.setText("点击下方按钮开始说话，或导入音频文件识别");
            resultText.setTextColor(getResources().getColor(R.color.tinyasr_dim));
            return;
        }
        resultText.setTextColor(getResources().getColor(R.color.tinyasr_text));
        resultText.setText(text);
        resultScroll.post(() -> resultScroll.fullScroll(ScrollView.FOCUS_DOWN));
    }

    private void resetResult() {
        committed.setLength(0);
        partial = "";
        finalText = "";
        showResult("");
        copyButton.setEnabled(false);
        clearButton.setEnabled(false);
    }

    private void prepareModel() {
        new Thread(() -> {
            try {
                modelDir = new File(getFilesDir(), "models");
                if (!modelDir.exists() && !modelDir.mkdirs()) {
                    throw new IllegalStateException("无法创建模型目录");
                }
                for (String name : MODEL_FILES) {
                    copyAssetIfNeeded(name);
                }
                File obsoleteYue = new File(modelDir, "yue.tzf");
                if (obsoleteYue.exists()) obsoleteYue.delete();
                String err = TinyAsrEngine.nativeLoadMulti(
                        new File(modelDir, "zh.tzf").getAbsolutePath(),
                        new File(modelDir, "en-es-it-pt.tzf").getAbsolutePath(),
                        new File(modelDir, "silero_vad.onnx").getAbsolutePath(),
                        new File(modelDir, "tinypar.tpar").getAbsolutePath(),
                        new File(modelDir, "tinylid.bin").getAbsolutePath());
                if (err != null) {
                    throw new IllegalStateException(err);
                }
                modelReady = true;
                ui.post(() -> {
                    statusText.setText("离线模型已就绪 · 普通话 / 英文自动识别");
                    micButton.setEnabled(true);
                    importButton.setEnabled(true);
                    setMicButtonStyle(false);
                    updateLangButtons();
                });
            } catch (Exception e) {
                ui.post(() -> {
                    statusText.setText("模型加载失败：" + e.getMessage());
                    Toast.makeText(this, "模型加载失败", Toast.LENGTH_LONG).show();
                });
            }
        }, "tinyasr-init").start();
    }

    private void copyAssetIfNeeded(String name) throws Exception {
        File target = new File(modelDir, name);
        long assetSize;
        try (InputStream probe = getAssets().open(name)) {
            assetSize = probe.available();
        }
        if (target.exists() && target.length() == assetSize) return;
        try (InputStream in = getAssets().open(name);
             OutputStream out = new FileOutputStream(target)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    /* ===== 方式一：实时语音输入 ===== */

    private void startRecording() {
        if (!modelReady || importing) return;
        String err = TinyAsrEngine.nativeStart(micLang);
        if (err != null) {
            statusText.setText("启动识别失败：" + err);
            return;
        }
        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf, SAMPLE_RATE);
        recorder = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize);
        if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
            recorder.release();
            recorder = null;
            TinyAsrEngine.nativeFinish();
            statusText.setText("麦克风初始化失败");
            return;
        }
        committed.setLength(0);
        partial = "";
        finalText = "";
        recording = true;
        recorder.startRecording();

        ui.post(() -> {
            statusText.setText("正在聆听并离线识别…");
            setMicButtonStyle(true);
            importButton.setEnabled(false);
            updateLangButtons();
            showResult("");
            copyButton.setEnabled(false);
            clearButton.setEnabled(false);
        });

        recordThread = new Thread(() -> {
            short[] shorts = new short[1600];
            float[] floats = new float[1600];
            while (recording && recorder != null) {
                int n = recorder.read(shorts, 0, shorts.length);
                if (n <= 0) break;
                for (int i = 0; i < n; i++) floats[i] = shorts[i] / 32768f;
                String events = TinyAsrEngine.nativePush(Arrays.copyOf(floats, n));
                if (events != null) {
                    final String e = events;
                    ui.post(() -> handleEvents(e));
                }
            }
        }, "tinyasr-record");
        recordThread.start();
    }

    private void stopRecording() {
        recording = false;
        if (recorder != null) {
            try {
                recorder.stop();
            } catch (IllegalStateException ignored) {
            }
            recorder.release();
            recorder = null;
        }
        String events = TinyAsrEngine.nativeFinish();
        if (events != null) handleEvents(events);
        finalText = committed.toString().trim();
        ui.post(() -> {
            statusText.setText("识别完成 · 可一键复制");
            setMicButtonStyle(false);
            importButton.setEnabled(modelReady);
            updateLangButtons();
            showResult(finalText.isEmpty() ? "未识别到语音，请重试" : finalText);
            copyButton.setEnabled(!finalText.isEmpty());
            clearButton.setEnabled(!finalText.isEmpty());
        });
    }

    private void handleEvents(String json) {
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject ev = arr.getJSONObject(i);
                String type = ev.optString("type");
                if ("commit".equals(type)) {
                    AutoTranscriber.renderWords(ev.optJSONArray("words"), committed);
                    partial = "";
                } else if ("replace".equals(type)) {
                    committed.setLength(0);
                    AutoTranscriber.renderWords(ev.optJSONArray("words"), committed);
                    partial = "";
                } else if ("partial".equals(type)) {
                    JSONArray merged = new JSONArray();
                    JSONArray open = ev.optJSONArray("open");
                    JSONArray tail = ev.optJSONArray("tail");
                    if (open != null) for (int j = 0; j < open.length(); j++) merged.put(open.opt(j));
                    if (tail != null) for (int j = 0; j < tail.length(); j++) merged.put(tail.opt(j));
                    StringBuilder sb = new StringBuilder();
                    AutoTranscriber.renderWords(merged, sb);
                    partial = sb.toString();
                }
            }
            String display = committed.toString() + partial;
            if (!display.isEmpty()) {
                showResult(display);
            }
        } catch (Exception ignored) {
        }
    }

    /* ===== 方式二：导入音频文件识别（自动逐段检测语言） ===== */

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_AUDIO && resultCode == RESULT_OK && data != null && data.getData() != null) {
            startFileRecognition(data.getData());
        }
    }

    private String displayName(Uri uri) {
        String name = "所选音频";
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) name = c.getString(idx);
            }
        } catch (Exception ignored) {
        }
        return name;
    }

    private void startFileRecognition(Uri uri) {
        if (recording || importing || !modelReady) return;
        final String name = displayName(uri);
        importing = true;
        importCancelled = false;
        committed.setLength(0);
        partial = "";
        finalText = "";

        ui.post(() -> {
            statusText.setText("正在解码：" + name);
            micButton.setEnabled(false);
            importButton.setText("取消导入");
            updateLangButtons();
            showResult("");
            copyButton.setEnabled(false);
            clearButton.setEnabled(false);
        });

        new Thread(() -> {
            boolean cancelled = false;
            Exception error = null;
            try {
                AutoTranscriber transcriber = new AutoTranscriber((status, text) ->
                        ui.post(() -> {
                            applyStatus(status);
                            if (!text.isEmpty()) showResult(text);
                        }));
                AudioDecoder.decode(this, uri, new AudioDecoder.PcmSink() {
                    @Override
                    public void onDuration(long durationUs) {
                        transcriber.setDurationUs(durationUs);
                    }

                    @Override
                    public void onPcm(float[] pcm) throws Exception {
                        if (importCancelled) throw new InterruptedException("cancelled");
                        transcriber.feed(pcm);
                    }
                });
                if (importCancelled) throw new InterruptedException("cancelled");
                transcriber.finish();
                committed.setLength(0);
                committed.append(transcriber.result());
            } catch (InterruptedException e) {
                cancelled = true;
                TinyAsrEngine.nativeFileCancel();
            } catch (Exception e) {
                error = e;
                TinyAsrEngine.nativeFileCancel();
            }

            final boolean wasCancelled = cancelled;
            final Exception finalError = error;
            finalText = committed.toString().trim();
            ui.post(() -> {
                importing = false;
                micButton.setEnabled(modelReady);
                importButton.setText(IMPORT_LABEL);
                importButton.setEnabled(modelReady);
                updateLangButtons();
                if (wasCancelled) {
                    statusText.setText("已取消导入");
                } else if (finalError != null) {
                    statusText.setText("导入识别失败：" + finalError.getMessage());
                    Toast.makeText(this, "导入识别失败：" + finalError.getMessage(), Toast.LENGTH_LONG).show();
                } else {
                    statusText.setText("导入识别完成 · 可一键复制");
                }
                showResult(finalText.isEmpty() ? "未识别到语音，请换一个音频文件重试" : finalText);
                copyButton.setEnabled(!finalText.isEmpty());
                clearButton.setEnabled(!finalText.isEmpty());
            });
        }, "tinyasr-file").start();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startRecording();
            } else {
                Toast.makeText(this, "需要麦克风权限才能语音输入", Toast.LENGTH_SHORT).show();
            }
        }
    }

    @Override
    protected void onDestroy() {
        recording = false;
        importCancelled = true;
        if (recorder != null) {
            try { recorder.stop(); } catch (IllegalStateException ignored) {}
            recorder.release();
            recorder = null;
        }
        new Thread(TinyAsrEngine::nativeRelease, "tinyasr-release").start();
        super.onDestroy();
    }
}
