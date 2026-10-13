/*
 * KAMIGRAM_FIREBASE_LOGIN_R141 - ВХОД КАК В TELEGRAM, НО ПОЧТА + ПАРОЛЬ.
 *
 * Это ПОЛНОЭКРАННЫЙ фрагмент входа, а не пункт в настройках: он показывается
 * сразу при запуске приложения вместо экрана с номером телефона. Точка подмены -
 * LaunchActivity.getClientNotActivatedFragment(): когда режим Firebase включён и
 * вход через серверы Telegram запрещён (FIREBASE_ALLOW_AUTH=0), вместо
 * IntroActivity/LoginActivity (номер телефона + код из СМС) возвращается этот
 * фрагмент.
 *
 * Внешне - язык интерфейса самого Telegram: те же цвета темы
 * (Theme.key_windowBackgroundWhite* и key_windowBackgroundWhiteBlueButton),
 * тот же заголовок-подзаголовок-поля-кнопка, что на экране «Ваш номер телефона»,
 * те же отступы и размеры текста. Отдельной темы и отдельного дизайна нет.
 *
 * Логика одна кнопка «ПРОДОЛЖИТЬ»:
 *   1. accounts:signInWithPassword - если аккаунт уже есть;
 *   2. если база ответила EMAIL_NOT_FOUND - сразу accounts:signUp, то есть
 *      регистрация происходит тем же нажатием, никаких отдельных экранов;
 *   3. после входа создаётся ЛОКАЛЬНЫЙ профиль Telegram (без номера телефона:
 *      UserConfig.isClientActivated() == currentUser != null), и приложение
 *      переходит к списку чатов ровно так же, как после обычного входа -
 *      presentFragment(new MainTabsActivity()).
 *
 * Номер телефона не запрашивается НИГДЕ и ни в каком виде.
 */
package org.telegram.messenger.kamigram;

import android.content.Context;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.InputType;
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
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.MainTabsActivity;

public class KamiGramLoginFragment extends BaseFragment {

    private final int account;
    private EditText emailField;
    private EditText passwordField;
    private TextView statusView;
    private TextView nextButton;
    private boolean busy;

    public KamiGramLoginFragment(int account) {
        this.account = account;
    }

    /**
     * Экран входа вместо номера телефона. null - значит режим Firebase выключен
     * или пользователь сам разрешил вход через серверы Telegram, и тогда
     * LaunchActivity работает как обычно.
     */
    public static BaseFragment forAccount(int account) {
        try {
            if (!KamiGramFirebase.enabled()) {
                return null;
            }
            if (KamiGramFirebase.allowAuth()) {
                return null;
            }
            return new KamiGramLoginFragment(account);
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            return null;
        }
    }

    @Override
    public View createView(Context context) {
        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));

        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        int status = AndroidUtilities.getStatusBarHeight(context);
        content.setPadding(AndroidUtilities.dp(24), (status > 0 ? status : AndroidUtilities.dp(24))
                + AndroidUtilities.dp(28), AndroidUtilities.dp(24), AndroidUtilities.dp(24));
        scroll.addView(content, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* заголовок - как «Ваш номер телефона» на родном экране входа */
        TextView title = new TextView(context);
        title.setText("Ваша почта");
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 26);
        title.setTypeface(AndroidUtilities.bold());
        title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        content.addView(title, vertical(0));

        TextView subtitle = new TextView(context);
        subtitle.setText("Вход и регистрация - почта и пароль.\nНомер телефона не нужен.");
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        subtitle.setLineSpacing(AndroidUtilities.dp(2), 1f);
        subtitle.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        content.addView(subtitle, vertical(AndroidUtilities.dp(12)));

        emailField = field(context, "Почта",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, false);
        content.addView(emailField, vertical(AndroidUtilities.dp(28)));

        passwordField = field(context, "Пароль",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, true);
        content.addView(passwordField, vertical(AndroidUtilities.dp(12)));

        statusView = new TextView(context);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        statusView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        statusView.setText("Если такой почты в базе ещё нет - аккаунт создастся этим же нажатием.");
        content.addView(statusView, vertical(AndroidUtilities.dp(14)));

        /* кнопка - та же синяя круглёная, что «ДАЛЕЕ» на экране входа Telegram */
        nextButton = new TextView(context);
        nextButton.setText("ПРОДОЛЖИТЬ");
        nextButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        nextButton.setTypeface(AndroidUtilities.bold());
        nextButton.setGravity(Gravity.CENTER);
        nextButton.setTextColor(0xffffffff);
        nextButton.setLetterSpacing(0.04f);
        nextButton.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(10),
                Theme.getColor(Theme.key_windowBackgroundWhiteBlueButton)));
        nextButton.setClickable(true);
        nextButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                nextPressed();
            }
        });
        LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(48));
        buttonParams.topMargin = AndroidUtilities.dp(28);
        content.addView(nextButton, buttonParams);

        fragmentView = root;

        /* аккаунт Firebase уже есть, а локального профиля Telegram нет -
           доводим вход до конца сами, ничего не спрашивая */
        if (KamiGramFbAuth.signedIn() && !UserConfig.getInstance(account).isClientActivated()) {
            AndroidUtilities.runOnUIThread(new Runnable() {
                @Override
                public void run() {
                    finishLogin(false);
                }
            }, 250);
        }
        return fragmentView;
    }

    private EditText field(Context context, String hint, int inputType, boolean password) {
        EditText edit = new EditText(context);
        edit.setHint(hint);
        edit.setInputType(inputType);
        edit.setMaxLines(1);
        edit.setSingleLine(true);
        edit.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        edit.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        edit.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText));
        edit.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(10),
                Theme.getColor(Theme.key_windowBackgroundWhiteInputField)));
        edit.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(14),
                AndroidUtilities.dp(14), AndroidUtilities.dp(14));
        if (password) {
            edit.setTypeface(Typeface.DEFAULT);
        }
        return edit;
    }

    private static LinearLayout.LayoutParams vertical(int topMargin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = topMargin;
        return params;
    }

    private void nextPressed() {
        if (busy) {
            return;
        }
        String email = text(emailField);
        String password = text(passwordField);
        if (!email.contains("@")) {
            status("Введите почту", true);
            return;
        }
        if (password.length() < 6) {
            status("Пароль должен быть не короче 6 символов", true);
            return;
        }
        busy = true;
        nextButton.setAlpha(0.6f);
        status("Проверяем аккаунт…", false);
        KamiGramFbAuth.signInOrSignUp(email, password, new AuthResult());
    }

    private final class AuthResult implements KamiGramFbAuth.Callback {
        @Override
        public void onResult(final boolean ok, final String message) {
            AndroidUtilities.runOnUIThread(new Runnable() {
                @Override
                public void run() {
                    busy = false;
                    if (nextButton != null) {
                        nextButton.setAlpha(1f);
                    }
                    if (!ok) {
                        status(message == null ? "Firebase отклонил вход" : message, true);
                        return;
                    }
                    finishLogin(false);
                }
            });
        }
    }

    /**
     * Вход выполнен: создаём локальный профиль Telegram (без номера телефона) и
     * переходим к списку чатов тем же способом, каким это делает родной
     * LoginActivity после успешного входа.
     */
    private void finishLogin(boolean afterSignup) {
        try {
            KamiGramFirebase.createLocalAccount(account, KamiGramFbAuth.email());
            AndroidUtilities.hideKeyboard(getFragmentView());
            Bundle args = new Bundle();
            args.putBoolean("afterSignup", afterSignup);
            MainTabsActivity mainTabs = new MainTabsActivity();
            mainTabs.prepareDialogsActivity(args);
            presentFragment(mainTabs, true);
            KamiGramFirebase.onAuthChanged();
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            status("Не удалось открыть приложение: " + throwable.getClass().getSimpleName(), true);
        }
    }

    private void status(String text, boolean error) {
        if (statusView == null) {
            return;
        }
        statusView.setText(text);
        statusView.setTextColor(Theme.getColor(error ? Theme.key_color_red
                : Theme.key_windowBackgroundWhiteGrayText));
    }

    private static String text(TextView view) {
        try {
            return view == null || view.getText() == null ? "" : view.getText().toString().trim();
        } catch (Throwable ignore) {
            return "";
        }
    }

    @Override
    public void onFragmentDestroy() {
        busy = false;
        super.onFragmentDestroy();
    }

}
