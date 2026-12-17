package com.qlink.mobile;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.limelight.Game;
import com.limelight.binding.input.KeyboardTranslator;

/**
 * QLink 商业级远程桌面悬浮快捷控制栏：
 * - 一键切换「触控板模式 / 直点触屏模式」
 * - 一键弹出软键盘、一键鼠标右键、一键双指缩放/平移、一键旋转横竖屏、一键性能浮窗
 * - 常用 Windows 快捷键条（Esc / Win / Alt+Tab / 复制 / 粘贴 / 撤销 / 显示桌面 / 任务管理器 / Ctrl+Alt+Del）
 * - 底部提供高级菜单与断开连接入口
 */
public final class QLinkStreamToolbar {
    // Windows Virtual-Key codes matching KeyboardTranslator.getModifier() (left-modifier codes required!)
    private static final short VK_TAB = (short) KeyboardTranslator.VK_TAB;
    private static final short VK_LSHIFT = (short) KeyboardTranslator.VK_LSHIFT;
    private static final short VK_LCONTROL = (short) KeyboardTranslator.VK_LCONTROL;
    private static final short VK_LMENU = (short) KeyboardTranslator.VK_LMENU;
    private static final short VK_ESCAPE = (short) KeyboardTranslator.VK_ESCAPE;
    private static final short VK_DELETE = 0x2E;
    private static final short VK_C = (short) KeyboardTranslator.VK_C;
    private static final short VK_D = (short) KeyboardTranslator.VK_D;
    private static final short VK_V = (short) KeyboardTranslator.VK_V;
    private static final short VK_Z = (short) KeyboardTranslator.VK_Z;
    private static final short VK_LWIN = (short) KeyboardTranslator.VK_LWIN;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private Dialog activeDialog;

    public void show(Game game) {
        if (game == null || game.isFinishing()) return;
        dismiss();

        Dialog dialog = new Dialog(game);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);

        LinearLayout root = new LinearLayout(game);
        root.setOrientation(LinearLayout.VERTICAL);
        int padH = dp(game, 16);
        int padV = dp(game, 14);
        root.setPadding(padH, padV, padH, padV);
        root.setBackground(roundRect(Color.parseColor("#EE0E1525"), dp(game, 18), Color.parseColor("#334F7CFF"), dp(game, 1)));

        // --- Header ---
        LinearLayout header = new LinearLayout(game);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(game);
        title.setText("QLink 远控工具栏");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        title.getPaint().setFakeBoldText(true);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        header.addView(title, titleLp);

        TextView modeBadge = new TextView(game);
        modeBadge.setText(game.qlinkGetTouchModeLabel());
        modeBadge.setTextColor(Color.parseColor("#93C5FD"));
        modeBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        modeBadge.setPadding(dp(game, 10), dp(game, 4), dp(game, 10), dp(game, 4));
        modeBadge.setBackground(roundRect(Color.parseColor("#263B82F6"), dp(game, 99), Color.parseColor("#553B82F6"), dp(game, 1)));
        header.addView(modeBadge);

        TextView closeBtn = new TextView(game);
        closeBtn.setText("✕");
        closeBtn.setTextColor(Color.parseColor("#94A3B8"));
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        closeBtn.setPadding(dp(game, 12), dp(game, 4), dp(game, 4), dp(game, 4));
        closeBtn.setOnClickListener(v -> dismiss());
        header.addView(closeBtn);
        root.addView(header);

        // --- Row 1: Core Controls (2x3 grid using 2 rows of 3) ---
        LinearLayout row1 = makeRow(game, dp(game, 12));
        addActionTile(game, row1, "🖱️", "触控 / 直点", () -> {
            String nextLabel = game.qlinkToggleTouchMode();
            modeBadge.setText(nextLabel);
            dismiss();
        });
        addActionTile(game, row1, "⌨️", "弹出键盘", () -> {
            dismiss();
            uiHandler.postDelayed(() -> {
                if (!game.isFinishing()) {
                    game.toggleKeyboard();
                }
            }, 150);
        });
        addActionTile(game, row1, "👆", "点右键", () -> {
            dismiss();
            game.qlinkSendRightClick();
        });
        root.addView(row1);

        LinearLayout row2 = makeRow(game, dp(game, 8));
        addActionTile(game, row2, "🔍", "缩放/平移", () -> {
            dismiss();
            game.toggleZoomMode();
        });
        addActionTile(game, row2, "🔄", "横竖屏", () -> {
            dismiss();
            game.qlinkToggleOrientation();
        });
        addActionTile(game, row2, "📊", "性能浮窗", () -> {
            dismiss();
            game.toggleHUD();
        });
        root.addView(row2);

        // --- Row 2: Windows Shortcuts (Horizontal Scroll) ---
        TextView scLabel = new TextView(game);
        scLabel.setText("常用 Windows 快捷键");
        scLabel.setTextColor(Color.parseColor("#94A3B8"));
        scLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        LinearLayout.LayoutParams scLabelLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        scLabelLp.topMargin = dp(game, 12);
        scLabelLp.bottomMargin = dp(game, 6);
        root.addView(scLabel, scLabelLp);

        HorizontalScrollView hScroll = new HorizontalScrollView(game);
        hScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout scRow = new LinearLayout(game);
        scRow.setOrientation(LinearLayout.HORIZONTAL);

        addShortcutChip(game, scRow, "Esc", () -> fireKeys(game, new short[]{VK_ESCAPE}));
        addShortcutChip(game, scRow, "Win", () -> fireKeys(game, new short[]{VK_LWIN}));
        addShortcutChip(game, scRow, "Alt+Tab", () -> fireKeys(game, new short[]{VK_LMENU, VK_TAB}));
        addShortcutChip(game, scRow, "复制", () -> fireKeys(game, new short[]{VK_LCONTROL, VK_C}));
        addShortcutChip(game, scRow, "粘贴", () -> fireKeys(game, new short[]{VK_LCONTROL, VK_V}));
        addShortcutChip(game, scRow, "撤销", () -> fireKeys(game, new short[]{VK_LCONTROL, VK_Z}));
        addShortcutChip(game, scRow, "显示桌面", () -> fireKeys(game, new short[]{VK_LWIN, VK_D}));
        addShortcutChip(game, scRow, "任务管理器", () -> fireKeys(game, new short[]{VK_LCONTROL, VK_LSHIFT, VK_ESCAPE}));
        addShortcutChip(game, scRow, "Ctrl+Alt+Del", () -> fireKeys(game, new short[]{VK_LCONTROL, VK_LMENU, VK_DELETE}));

        hScroll.addView(scRow);
        root.addView(hScroll);

        // --- Footer: Advanced Menu + Disconnect ---
        LinearLayout footer = makeRow(game, dp(game, 12));

        TextView advBtn = makeFooterButton(game, "⚙️ 高级设置", Color.parseColor("#1E293B"), Color.parseColor("#E2E8F0"));
        advBtn.setOnClickListener(v -> {
            dismiss();
            game.qlinkShowAdvancedMenu();
        });
        LinearLayout.LayoutParams fLp1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        fLp1.setMarginEnd(dp(game, 8));
        footer.addView(advBtn, fLp1);

        TextView discBtn = makeFooterButton(game, "🔌 断开连接", Color.parseColor("#7F1D1D"), Color.parseColor("#FCA5A5"));
        discBtn.setOnClickListener(v -> {
            dismiss();
            game.qlinkDisconnect();
        });
        LinearLayout.LayoutParams fLp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        footer.addView(discBtn, fLp2);

        root.addView(footer);

        dialog.setContentView(root);
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams lp = win.getAttributes();
            int screenW = game.getResources().getDisplayMetrics().widthPixels;
            lp.width = Math.min(dp(game, 380), (int) (screenW * 0.92f));
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.gravity = Gravity.CENTER;
            lp.dimAmount = 0.45f;
            win.setAttributes(lp);
        }

        activeDialog = dialog;
        dialog.show();
    }

    public void dismiss() {
        if (activeDialog != null) {
            try {
                if (activeDialog.isShowing()) activeDialog.dismiss();
            } catch (Throwable ignored) {}
            activeDialog = null;
        }
    }

    private void fireKeys(Game game, short[] keys) {
        dismiss();
        game.sendKeys(keys);
    }

    private static LinearLayout makeRow(Context ctx, int topMarginPx) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topMarginPx;
        row.setLayoutParams(lp);
        return row;
    }

    private static void addActionTile(Context ctx, LinearLayout row, String emoji, String label, Runnable onClick) {
        LinearLayout tile = new LinearLayout(ctx);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setPadding(dp(ctx, 8), dp(ctx, 10), dp(ctx, 8), dp(ctx, 10));
        tile.setBackground(roundRect(Color.parseColor("#182235"), dp(ctx, 12), Color.parseColor("#26354F"), dp(ctx, 1)));
        tile.setClickable(true);
        tile.setOnClickListener(v -> onClick.run());

        TextView iconTv = new TextView(ctx);
        iconTv.setText(emoji);
        iconTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        iconTv.setGravity(Gravity.CENTER);
        tile.addView(iconTv);

        TextView labelTv = new TextView(ctx);
        labelTv.setText(label);
        labelTv.setTextColor(Color.parseColor("#E2E8F0"));
        labelTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        labelTv.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lLp.topMargin = dp(ctx, 4);
        tile.addView(labelTv, lLp);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        if (row.getChildCount() > 0) lp.setMarginStart(dp(ctx, 8));
        row.addView(tile, lp);
    }

    private static void addShortcutChip(Context ctx, LinearLayout row, String label, Runnable onClick) {
        TextView chip = new TextView(ctx);
        chip.setText(label);
        chip.setTextColor(Color.parseColor("#DBEAFE"));
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        chip.setPadding(dp(ctx, 12), dp(ctx, 7), dp(ctx, 12), dp(ctx, 7));
        chip.setBackground(roundRect(Color.parseColor("#1E293B"), dp(ctx, 10), Color.parseColor("#334155"), dp(ctx, 1)));
        chip.setClickable(true);
        chip.setOnClickListener(v -> onClick.run());

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMarginEnd(dp(ctx, 8));
        row.addView(chip, lp);
    }

    private static TextView makeFooterButton(Context ctx, String label, int bgColor, int textColor) {
        TextView btn = new TextView(ctx);
        btn.setText(label);
        btn.setTextColor(textColor);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(ctx, 10), dp(ctx, 10), dp(ctx, 10), dp(ctx, 10));
        btn.setBackground(roundRect(bgColor, dp(ctx, 12), Color.TRANSPARENT, 0));
        btn.setClickable(true);
        return btn;
    }

    private static GradientDrawable roundRect(int fillColor, int radiusPx, int strokeColor, int strokePx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(radiusPx);
        if (strokePx > 0) d.setStroke(strokePx, strokeColor);
        return d;
    }

    private static int dp(Context ctx, int dpVal) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, dpVal, ctx.getResources().getDisplayMetrics()));
    }
}
