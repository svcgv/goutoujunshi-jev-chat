package com.jev.qa.chat;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Deterministic third-party chat surface for overlay QA only. */
public final class MainActivity extends Activity {
    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private TextView message(String text, boolean mine) {
        TextView row = new TextView(this);
        row.setText(text);
        row.setTextSize(17);
        row.setTextColor(Color.rgb(24, 28, 24));
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(10), dp(14), dp(10));
        row.setBackgroundColor(mine ? Color.rgb(214, 240, 217) : Color.WHITE);
        row.setId(getPackageName().equals("com.tencent.mobileqq") ? R.id.mjn : R.id.bkl);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = mine ? Gravity.END : Gravity.START;
        lp.setMargins(dp(18), dp(8), dp(18), dp(8));
        row.setLayoutParams(lp);
        return row;
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        renderChat();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        renderChat();
    }

    private void renderChat() {
        String conversationTitle = getIntent().getStringExtra("qa_title");
        if (conversationTitle == null || conversationTitle.isBlank()) conversationTitle = "小林";
        boolean hideTitle = getIntent().getBooleanExtra("qa_hide_title", false);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(238, 235, 229));

        if (!hideTitle) {
            TextView title = new TextView(this);
            title.setText(conversationTitle);
            title.setTextSize(20);
            title.setGravity(Gravity.CENTER);
            title.setTextColor(Color.rgb(24, 28, 24));
            title.setPadding(dp(8), dp(18), dp(8), dp(18));
            root.addView(title, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        ScrollView scroll = new ScrollView(this);
        LinearLayout messages = new LinearLayout(this);
        messages.setOrientation(LinearLayout.VERTICAL);
        messages.setPadding(0, dp(12), 0, dp(12));
        if (conversationTitle.equals("小周")) {
            messages.addView(message("下周有空吃个饭吗？", false));
            messages.addView(message("可以，周四晚上怎么样？", true));
        } else {
            messages.addView(message("周六下午一起去看展吗？", false));
            messages.addView(message("我看下时间，晚点回你。", true));
            messages.addView(message("好，展馆两点开场。", false));
        }
        scroll.addView(messages);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        EditText composer = new EditText(this);
        composer.setHint("输入消息");
        composer.setTextSize(17);
        composer.setSingleLine(true);
        composer.setContentDescription("聊天输入框");
        composer.setId(getPackageName().equals("com.tencent.mobileqq") ? R.id.input : R.id.bkk);
        composer.setBackgroundColor(Color.WHITE);
        root.addView(composer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(58)));
        setContentView(root);
    }
}
