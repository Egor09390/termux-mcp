package com.termux.app.terminal.io;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.drawerlayout.widget.DrawerLayout;

import com.termux.app.TermuxActivity;
import com.termux.app.terminal.TermuxTerminalSessionActivityClient;
import com.termux.app.terminal.TermuxTerminalViewClient;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.extrakeys.ExtraKeysConstants;
import com.termux.shared.termux.extrakeys.ExtraKeysInfo;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.shared.termux.settings.properties.TermuxSharedProperties;
import com.termux.shared.termux.terminal.io.TerminalExtraKeys;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.json.JSONException;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public class TermuxTerminalExtraKeys extends TerminalExtraKeys {

    private static final String DEFAULT_COPY_KEYS =
        "[['CTRL','COPY',{key: 'FULL', popup: {key: 'SHARE-FULL', display: 'TXT'}}]]";

    private ExtraKeysInfo mExtraKeysInfo;
    private final Map<String, FullTranscriptCopyQueue> mFullCopyQueues = new HashMap<>();

    final TermuxActivity mActivity;
    final TermuxTerminalViewClient mTermuxTerminalViewClient;
    final TermuxTerminalSessionActivityClient mTermuxTerminalSessionActivityClient;

    private static final String LOG_TAG = "TermuxTerminalExtraKeys";

    public TermuxTerminalExtraKeys(TermuxActivity activity, @NonNull TerminalView terminalView,
                                   TermuxTerminalViewClient termuxTerminalViewClient,
                                   TermuxTerminalSessionActivityClient termuxTerminalSessionActivityClient) {
        super(terminalView);
        mActivity = activity;
        mTermuxTerminalViewClient = termuxTerminalViewClient;
        mTermuxTerminalSessionActivityClient = termuxTerminalSessionActivityClient;
        setExtraKeys();
    }

    private void setExtraKeys() {
        mExtraKeysInfo = null;
        try {
            String extrakeys = (String) mActivity.getProperties().getInternalPropertyValue(TermuxPropertyConstants.KEY_EXTRA_KEYS, true);
            String extraKeysStyle = (String) mActivity.getProperties().getInternalPropertyValue(TermuxPropertyConstants.KEY_EXTRA_KEYS_STYLE, true);

            // Use copy-keys-14 layout by default unless user explicitly customized extra-keys in termux.properties
            if (extrakeys == null || extrakeys.trim().isEmpty()
                || TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS.equals(extrakeys)) {
                extrakeys = DEFAULT_COPY_KEYS;
            }

            ExtraKeysConstants.ExtraKeyDisplayMap extraKeyDisplayMap = ExtraKeysInfo.getCharDisplayMapForStyle(extraKeysStyle);
            if (ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY.equals(extraKeyDisplayMap)
                && !TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_STYLE.equals(extraKeysStyle)) {
                Logger.logError(TermuxSharedProperties.LOG_TAG, "The style \"" + extraKeysStyle + "\" for the key \""
                    + TermuxPropertyConstants.KEY_EXTRA_KEYS_STYLE + "\" is invalid. Using default style instead.");
                extraKeysStyle = TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_STYLE;
            }

            mExtraKeysInfo = new ExtraKeysInfo(extrakeys, extraKeysStyle, ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        } catch (JSONException e) {
            Logger.showToast(mActivity, "Could not load extra-keys: " + e.toString(), true);
            try {
                mExtraKeysInfo = new ExtraKeysInfo(DEFAULT_COPY_KEYS, TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_STYLE, ExtraKeysConstants.CONTROL_CHARS_ALIASES);
            } catch (JSONException e2) {
                Logger.showToast(mActivity, "Can't create default extra keys", true);
                mExtraKeysInfo = null;
            }
        }
    }

    public ExtraKeysInfo getExtraKeysInfo() {
        return mExtraKeysInfo;
    }

    @SuppressLint("RtlHardcoded")
    @Override
    public void onTerminalExtraKeyButtonClick(View view, String key, boolean ctrlDown, boolean altDown, boolean shiftDown, boolean fnDown) {
        if ("COPY".equals(key)) {
            copyLastOutput();
        } else if ("FULL".equals(key)) {
            copyFullTranscriptPart();
        } else if ("SHARE-FULL".equals(key)) {
            saveFullTranscriptToDownloads();
        } else if ("KEYBOARD".equals(key)) {
            if (mTermuxTerminalViewClient != null)
                mTermuxTerminalViewClient.onToggleSoftKeyboardRequest();
        } else if ("DRAWER".equals(key)) {
            DrawerLayout drawerLayout = mTermuxTerminalViewClient.getActivity().getDrawer();
            if (drawerLayout.isDrawerOpen(Gravity.LEFT))
                drawerLayout.closeDrawer(Gravity.LEFT);
            else
                drawerLayout.openDrawer(Gravity.LEFT);
        } else if ("PASTE".equals(key)) {
            if (mTermuxTerminalSessionActivityClient != null)
                mTermuxTerminalSessionActivityClient.onPasteTextFromClipboard(null);
        } else if ("SCROLL".equals(key)) {
            TerminalView terminalView = mTermuxTerminalViewClient.getActivity().getTerminalView();
            if (terminalView != null && terminalView.mEmulator != null)
                terminalView.mEmulator.toggleAutoScrollDisabled();
        } else {
            super.onTerminalExtraKeyButtonClick(view, key, ctrlDown, altDown, shiftDown, fnDown);
        }
    }

    private String getCurrentTranscript() {
        TerminalSession session = mActivity.getCurrentSession();
        if (session == null) return "";
        TerminalEmulator emu = session.getEmulator();
        if (emu == null || emu.getScreen() == null) return "";
        String text = emu.getScreen().getTranscriptText();
        return text != null ? text.trim() : "";
    }

    private void copyToClipboard(String label, String text) {
        ClipboardManager cm = (ClipboardManager) mActivity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) {
            Toast.makeText(mActivity, "Clipboard unavailable", Toast.LENGTH_SHORT).show();
            return;
        }
        cm.setPrimaryClip(ClipData.newPlainText(label, text));
    }

    private void copyLastOutput() {
        String transcript = getCurrentTranscript();
        if (transcript.isEmpty()) {
            Toast.makeText(mActivity, "Терминал пуст", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] lines = transcript.split("\\r?\\n");
        int end = lines.length - 1;
        while (end >= 0 && lines[end].trim().isEmpty()) end--;
        if (end < 0) {
            Toast.makeText(mActivity, "Терминал пуст", Toast.LENGTH_SHORT).show();
            return;
        }

        // Find the previous prompt line (ending with "$ ", "# ", or containing "@...:")
        int promptIdx = -1;
        for (int i = end - 1; i >= 0; i--) {
            String l = lines[i].trim();
            if (l.endsWith("$") || l.endsWith("#") || l.contains("$ ") || l.contains("# ")) {
                promptIdx = i;
                break;
            }
        }

        int start = promptIdx >= 0 ? promptIdx : Math.max(0, end - 40);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i <= end; i++) {
            if (i > start) sb.append('\n');
            sb.append(lines[i]);
        }
        copyToClipboard("Termux Output", sb.toString());
        Toast.makeText(mActivity, "Скопирован последний вывод", Toast.LENGTH_SHORT).show();
    }

    private void copyFullTranscriptPart() {
        TerminalSession session = mActivity.getCurrentSession();
        String transcript = getCurrentTranscript();
        if (session == null || transcript.isEmpty()) {
            Toast.makeText(mActivity, "Терминал пуст", Toast.LENGTH_SHORT).show();
            return;
        }

        String handle = session.mHandle != null ? session.mHandle : "default";
        FullTranscriptCopyQueue queue = mFullCopyQueues.get(handle);
        if (queue == null || !queue.matchesTranscript(transcript)) {
            queue = new FullTranscriptCopyQueue(transcript);
            mFullCopyQueues.put(handle, queue);
        }

        int partNum = queue.getCurrentPartNumber();
        int totalParts = queue.getPartCount();
        boolean isLast = queue.isLastPart();
        String chunk = queue.nextPart();
        copyToClipboard("Termux Full Transcript", chunk);

        if (totalParts <= 1) {
            Toast.makeText(mActivity, "Скопирован весь вывод", Toast.LENGTH_SHORT).show();
        } else if (isLast) {
            Toast.makeText(mActivity, "Скопирована последняя часть (" + partNum + "/" + totalParts + ")", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(mActivity, "Скопирована часть " + partNum + "/" + totalParts + " (нажмите FULL ещё раз)", Toast.LENGTH_SHORT).show();
        }
    }

    private void saveFullTranscriptToDownloads() {
        final String transcript = getCurrentTranscript();
        if (transcript.isEmpty()) {
            Toast.makeText(mActivity, "Терминал пуст", Toast.LENGTH_SHORT).show();
            return;
        }

        final String filename = "termux-transcript-"
            + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt";

        new Thread(() -> {
            try {
                byte[] bytes = transcript.getBytes(StandardCharsets.UTF_8);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.DISPLAY_NAME, filename);
                    values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                    values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    Uri uri = mActivity.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (uri == null) throw new Exception("MediaStore insert returned null");
                    try (OutputStream os = mActivity.getContentResolver().openOutputStream(uri)) {
                        if (os == null) throw new Exception("Could not open output stream");
                        os.write(bytes);
                    }
                } else {
                    File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    if (!downloads.exists()) downloads.mkdirs();
                    File outFile = new File(downloads, filename);
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        fos.write(bytes);
                    }
                }
                mActivity.runOnUiThread(() ->
                    Toast.makeText(mActivity, "Сохранено в Downloads/" + filename, Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                mActivity.runOnUiThread(() ->
                    Toast.makeText(mActivity, "Ошибка сохранения: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }).start();
    }
}
