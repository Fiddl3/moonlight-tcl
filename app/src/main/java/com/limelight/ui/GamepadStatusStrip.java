package com.limelight.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.limelight.R;
import com.limelight.binding.input.GamepadBatteryMonitor;

import java.util.List;

/**
 * Compact glassmorphic header pills showing every connected gamepad with player index (when >1),
 * battery glyph and live charge percentage. Hidden when no pad is attached.
 */
public final class GamepadStatusStrip extends LinearLayout {
    private static final int COLOR_NORMAL = 0xFFE2E8F0;
    private static final int COLOR_CHARGING = 0xFF4ADE80;
    private static final int COLOR_LOW = 0xFFF87171;
    private static final int COLOR_INDEX = 0xFF94A3B8;

    public GamepadStatusStrip(Context context) {
        super(context);
        init();
    }

    public GamepadStatusStrip(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setFocusable(false);
        setVisibility(GONE);
    }

    public void setGamepads(List<GamepadBatteryMonitor.Entry> gamepads) {
        removeAllViews();
        if (gamepads == null || gamepads.isEmpty()) {
            setVisibility(GONE);
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        boolean showIndex = gamepads.size() > 1;
        for (int i = 0; i < gamepads.size(); i++) {
            GamepadBatteryMonitor.Entry pad = gamepads.get(i);
            boolean known = pad.percent >= 0;
            boolean low = known && !pad.charging && pad.percent <= GamepadNoticeOverlay.LOW_BATTERY_PERCENT;
            int tint = pad.charging ? COLOR_CHARGING : low ? COLOR_LOW : COLOR_NORMAL;

            LinearLayout pill = new LinearLayout(getContext());
            pill.setOrientation(HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setFocusable(false);
            pill.setBackgroundResource(R.drawable.gamepad_chip_bg);
            pill.setPadding(Math.round(9 * density), 0, Math.round(10 * density), 0);
            LayoutParams pillParams = new LayoutParams(LayoutParams.WRAP_CONTENT, Math.round(32 * density));
            if (i > 0) {
                pillParams.setMarginStart(Math.round(6 * density));
            }
            addView(pill, pillParams);

            ImageView glyph = new ImageView(getContext());
            glyph.setImageResource(R.drawable.ic_gamepad_small);
            glyph.setColorFilter(tint);
            LayoutParams glyphParams = new LayoutParams(Math.round(16 * density), Math.round(16 * density));
            pill.addView(glyph, glyphParams);

            if (showIndex) {
                TextView idx = new TextView(getContext());
                idx.setText(String.valueOf(i + 1));
                idx.setTextSize(10);
                idx.setTypeface(Typeface.DEFAULT_BOLD);
                idx.setTextColor(COLOR_INDEX);
                idx.setIncludeFontPadding(false);
                LayoutParams idxParams = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
                idxParams.setMarginStart(Math.round(3 * density));
                pill.addView(idx, idxParams);
            }

            BatteryDrawable battery = new BatteryDrawable(getContext());
            battery.setLevel(pad.percent, pad.charging, low);
            ImageView level = new ImageView(getContext());
            level.setImageDrawable(battery);
            LayoutParams levelParams = new LayoutParams(Math.round(22 * density), Math.round(11 * density));
            levelParams.setMarginStart(Math.round(5 * density));
            pill.addView(level, levelParams);

            if (known) {
                TextView pct = new TextView(getContext());
                pct.setText((pad.charging ? "\u26A1" : "") + pad.percent + "%");
                pct.setTextSize(12);
                pct.setTypeface(Typeface.DEFAULT_BOLD);
                pct.setTextColor(tint);
                pct.setSingleLine(true);
                pct.setIncludeFontPadding(false);
                LayoutParams pctParams = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
                pctParams.setMarginStart(Math.round(5 * density));
                pill.addView(pct, pctParams);
            }
        }
        setVisibility(View.VISIBLE);
    }
}
