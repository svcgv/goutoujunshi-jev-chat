package com.jev.qa.clipboard;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.widget.Toast;

/** Debug-only helper for entering UTF-8 test text through adb on the isolated emulator. */
public final class ClipboardActivity extends Activity {
    private static final String EXTRA_TEXT = "text";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        String text = getIntent().getStringExtra(EXTRA_TEXT);
        if (text == null) text = "";
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText("QA test text", text));
        Toast.makeText(this, "QA text copied", Toast.LENGTH_SHORT).show();
        finish();
    }
}
