/*
 * KAMIGRAM_FIREBASE_AUTH_R140 - окно входа/регистрации: ПОЧТА + ПАРОЛЬ.
 *
 * Форма в стиле Sakura (цвета активной темы Telegram, без отдельной темы и без
 * единого изменения дизайна самого Telegram): почта, пароль, кнопка «Войти»,
 * кнопка «Регистрация», строка состояния и, когда аккаунт уже есть, кнопка
 * «Выйти». Диалог открывается из центра Sakura («Аккаунт Firebase») и
 * автоматически при старте, если Firebase Realtime включён, а входа ещё нет.
 */
package org.telegram.messenger.kamigram;

import android.app.Dialog;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;

public final class KamiGramFbLogin {

    private KamiGramFbLogin() {
    }

    private static Dialog shown;
    private static boolean asked;

    /** Открыть окно аккаунта Firebase. */
    public static void show(final Context context) {
        if (context == null) {
            return;
        }
        dismiss();
        final ScrollView scroll = new ScrollView(context);
        scroll.setClipToPadding(false);

        final LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(rounded(ThemeHook.surfaceNested(), 20));
        root.setPadding(dp(16), dp(16), dp(16), dp(16));
        scroll.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final TextView head = new TextView(context);
        head.setText("Аккаунт Firebase");
        head.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        head.setTypeface(AndroidUtilities.bold());
        head.setTextColor(ThemeHook.primaryText());
        root.addView(head, params(dp(0)));

        final TextView mail = new EditText(context);
        mail.setHint("Почта");
        mail.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        mail.setMaxLines(1);
        styleField(mail);
        final LinearLayout.LayoutParams mailParams = params(dp(12));
        root.addView(mail, mailParams);

        final TextView pass = new EditText(context);
        pass.setHint("Пароль");
        pass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pass.setMaxLines(1);
        styleField(pass);
        root.addView(pass, params(dp(8)));

        final TextView status = new TextView(context);
        status.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        status.setTextColor(ThemeHook.secondaryText());
        status.setText(statusText());
        final LinearLayout.LayoutParams statusParams = params(dp(10));
        root.addView(status, statusParams);

        final TextView signIn = new TextView(context);
        signIn.setText("Войти");
        styleButton(signIn, true);
        final LinearLayout.LayoutParams signInParams = params(dp(6));
        root.addView(signIn, signInParams);

        final TextView signUp = new TextView(context);
        signUp.setText("Регистрация");
        styleButton(signUp, false);
        root.addView(signUp, params(dp(6)));

        final TextView signOut = new TextView(context);
        signOut.setText("Выйти из аккаунта");
        styleButton(signOut, false);
        signOut.setVisibility(KamiGramFbAuth.signedIn() ? View.VISIBLE : View.GONE);
        root.addView(signOut, params(dp(6)));

        final Dialog dialog = KamiGramDialog.create(context).title(null).content(scroll).show();
        shown = dialog;

        final KamiGramFbAuth.Callback callback = new AuthCallback(status, signOut, context);
        signIn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                status.setText("Входим…");
                status.setTextColor(ThemeHook.secondaryText());
                KamiGramFbAuth.signIn(text(mail), text(pass), callback);
            }
        });
        signUp.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                status.setText("Регистрируем…");
                status.setTextColor(ThemeHook.secondaryText());
                KamiGramFbAuth.signUp(text(mail), text(pass), callback);
            }
        });
        signOut.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                KamiGramFbAuth.signOut();
                KamiGramFirebase.onAuthChanged();
                status.setText("Аккаунт отключён");
                status.setTextColor(ThemeHook.secondaryText());
                signOut.setVisibility(View.GONE);
            }
        });
    }

    /**
     * Автоматическое окно при старте: показывается один раз за сессию, только если
     * Firebase Realtime включён, а аккаунта (почта + пароль) ещё нет.
     */
    public static void showOnceIfNeeded(final Context context) {
        if (asked || context == null) {
            return;
        }
        if (!KamiGramFirebase.enabled() || KamiGramFbAuth.signedIn()) {
            return;
        }
        asked = true;
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                show(context);
            }
        }, 1200);
    }

    public static void dismiss() {
        Dialog dialog = shown;
        shown = null;
        if (dialog != null) {
            try {
                dialog.dismiss();
            } catch (Throwable ignore) {
                KamiGramLog.e(ignore);
            }
        }
    }

    private static String statusText() {
        if (!KamiGramFbAuth.signedIn()) {
            return "Войдите или зарегистрируйтесь - без аккаунта сообщения не отправляются";
        }
        String email = KamiGramFbAuth.email();
        return "Аккаунт: " + (TextUtils.isEmpty(email) ? "подключён" : email);
    }

    private static String text(TextView view) {
        try {
            return view.getText() == null ? "" : view.getText().toString();
        } catch (Throwable ignore) {
            return "";
        }
    }

    /* ------------------------------------------------------------------ оформление */

    private static final class AuthCallback implements KamiGramFbAuth.Callback {

        private final TextView status;
        private final TextView signOut;
        private final Context context;

        AuthCallback(TextView status, TextView signOut, Context context) {
            this.status = status;
            this.signOut = signOut;
            this.context = context;
        }

        @Override
        public void onResult(final boolean ok, final String message) {
            AndroidUtilities.runOnUIThread(new Runnable() {
                @Override
                public void run() {
                    if (status == null) {
                        return;
                    }
                    status.setText(message == null ? (ok ? "Готово" : "Ошибка") : message);
                    status.setTextColor(ok ? ThemeHook.green() : ThemeHook.red());
                    if (ok) {
                        if (signOut != null) {
                            signOut.setVisibility(View.VISIBLE);
                        }
                        KamiGramFirebase.onAuthChanged();
                        dismiss();
                        KamiGramUi.notify(context, "Firebase: вход выполнен");
                    }
                }
            });
        }
    }

    private static void styleField(TextView field) {
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        field.setTextColor(ThemeHook.primaryText());
        field.setHintTextColor(ThemeHook.secondaryText());
        field.setPadding(dp(14), dp(12), dp(14), dp(12));
        field.setBackground(rounded(ThemeHook.surface(), 14));
        field.setSingleLine(true);
    }

    private static void styleButton(TextView button, boolean primary) {
        button.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        button.setTypeface(AndroidUtilities.bold());
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(14), dp(13), dp(14), dp(13));
        if (primary) {
            button.setTextColor(ThemeHook.onAccent());
            button.setBackground(gradient(ThemeHook.accent(), ThemeHook.accent(), 14));
        } else {
            button.setTextColor(ThemeHook.primaryText());
            button.setBackground(rounded(ThemeHook.surface(), 14));
        }
        press(button);
    }

    private static void press(View view) {
        view.setClickable(true);
        view.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, android.view.MotionEvent event) {
                switch (event.getAction()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        v.animate().scaleX(0.97f).scaleY(0.97f).alpha(0.9f).setDuration(60).start();
                        break;
                    case android.view.MotionEvent.ACTION_UP:
                    case android.view.MotionEvent.ACTION_CANCEL:
                        v.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(80).start();
                        break;
                    default:
                        break;
                }
                return false;
            }
        });
    }

    private static LinearLayout.LayoutParams params(int topMargin) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = topMargin;
        return p;
    }

    private static GradientDrawable rounded(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private static GradientDrawable gradient(int start, int end, int radius) {
        GradientDrawable drawable = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[]{start, end});
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private static int dp(float value) {
        return (int) (value * AndroidUtilities.density);
    }
}
