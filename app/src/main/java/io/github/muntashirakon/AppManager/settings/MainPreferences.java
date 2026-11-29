// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.muntashirakon.AppManager.settings;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.FragmentActivity;
import androidx.lifecycle.ViewModelProvider;
import androidx.preference.Preference;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.rikka.shizuku.Shizuku;
import io.github.muntashirakon.AppManager.R;
import io.github.muntashirakon.AppManager.logs.Log;
import io.github.muntashirakon.AppManager.self.life.BuildExpiryChecker;
import io.github.muntashirakon.AppManager.self.life.FundingCampaignChecker;
import io.github.muntashirakon.AppManager.servermanager.LocalServer;
import io.github.muntashirakon.AppManager.servermanager.ShizukuServerStarter;
import io.github.muntashirakon.AppManager.utils.LangUtils;
import io.github.muntashirakon.AppManager.utils.ThreadUtils;
import io.github.muntashirakon.AppManager.utils.UIUtils;

public class MainPreferences extends PreferenceFragment {
    private static final String TAG = MainPreferences.class.getSimpleName();

    @NonNull
    public static MainPreferences getInstance(@Nullable String key, boolean dualPane) {
        MainPreferences preferences = new MainPreferences();
        Bundle args = new Bundle();
        args.putString(PREF_KEY, key);
        args.putBoolean(PREF_SECONDARY, dualPane);
        preferences.setArguments(args);
        return preferences;
    }

    private static final int SHIZUKU_PERMISSION_REQUEST_CODE = 1;
    private static final String SHIZUKU_URL = "https://shizuku.rikka.me";

    private static final List<String> MODE_NAMES = Arrays.asList(
            Ops.MODE_AUTO,
            Ops.MODE_ROOT,
            Ops.MODE_ADB_OVER_TCP,
            Ops.MODE_ADB_WIFI,
            Ops.MODE_NO_ROOT);

    private FragmentActivity mActivity;
    private MainPreferencesViewModel mModel;
    private Preference mModePref;
    private Preference mLocalePref;
    @Nullable
    private Preference mShizukuModePref;
    private String[] mModes;
    private final AtomicBoolean mShizukuSetupPending = new AtomicBoolean(false);

    private final Shizuku.OnBinderReceivedListener mBinderReceivedListener = this::updateShizukuStatus;
    private final Shizuku.OnBinderDeadListener mBinderDeadListener = this::onShizukuBinderDead;
    private final Shizuku.OnRequestPermissionResultListener mShizukuPermissionResultListener =
            this::onShizukuPermissionResult;

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        setPreferencesFromResource(R.xml.preferences_main, rootKey);
        getPreferenceManager().setPreferenceDataStore(new SettingsDataStore());
        mModel = new ViewModelProvider(requireActivity()).get(MainPreferencesViewModel.class);
        mActivity = requireActivity();
        // Expiry notice
        Preference buildExpiringNotice = requirePreference("app_manager_expiring_notice");
        buildExpiringNotice.setVisible(!Boolean.FALSE.equals(BuildExpiryChecker.buildExpired()));
        // Funding campaign notice
        Preference fundingCampaignNotice = requirePreference("funding_campaign_notice");
        fundingCampaignNotice.setVisible(FundingCampaignChecker.campaignRunning());
        // Custom locale
        mLocalePref = requirePreference("custom_locale");
        // Mode of operation
        mModePref = requirePreference("mode_of_operations");
        mModes = getResources().getStringArray(R.array.modes);
        // Shizuku mode
        mShizukuModePref = requirePreference("pref_key_shizuku_mode");
        mShizukuModePref.setOnPreferenceClickListener(preference -> {
            onShizukuModeClicked();
            return true;
        });

        mModel.getOperationCompletedLiveData().observe(requireActivity(), completed -> {
            if (requireActivity() instanceof SettingsActivity) {
                ((SettingsActivity) requireActivity()).progressIndicator.hide();
            }
            UIUtils.displayShortToast(R.string.the_operation_was_successful);
        });
    }

    @Override
    public void onStart() {
        super.onStart();
        registerShizukuListeners();
        if (mModePref != null) {
            updateModeOfOpsSummary();
        }
        if (mLocalePref != null) {
            mLocalePref.setSummary(getLanguageName());
        }
        updateShizukuStatus();
    }

    @Override
    public void onStop() {
        unregisterShizukuListeners();
        super.onStop();
    }

    @Override
    public int getTitle() {
        return R.string.settings;
    }

    public CharSequence getLanguageName() {
        String langTag = Prefs.Appearance.getLanguage();
        if (LangUtils.LANG_AUTO.equals(langTag)) {
            return getString(R.string.auto);
        }
        Locale locale = Locale.forLanguageTag(langTag);
        return locale.getDisplayName(locale);
    }

    private void updateModeOfOpsSummary() {
        if (mModePref == null || mActivity == null) {
            return;
        }
        mModePref.setSummary(getString(R.string.mode_of_op_with_inferred_mode_of_op,
                mModes[MODE_NAMES.indexOf(Ops.getMode())], Ops.getInferredMode(mActivity)));
    }

    private void registerShizukuListeners() {
        try {
            Shizuku.addBinderReceivedListener(mBinderReceivedListener);
            Shizuku.addBinderDeadListener(mBinderDeadListener);
            Shizuku.addRequestPermissionResultListener(mShizukuPermissionResultListener);
        } catch (RuntimeException e) {
            Log.e(TAG, e);
        }
    }

    private void unregisterShizukuListeners() {
        try {
            Shizuku.removeBinderReceivedListener(mBinderReceivedListener);
            Shizuku.removeBinderDeadListener(mBinderDeadListener);
            Shizuku.removeRequestPermissionResultListener(mShizukuPermissionResultListener);
        } catch (RuntimeException e) {
            Log.e(TAG, e);
        }
    }

    /**
     * Updates the status summary of the Shizuku entry: "no" when Shizuku is unavailable or
     * unauthorized, "yes" when it is authorized and the binder is alive.
     */
    private void updateShizukuStatus() {
        if (!isAdded() || mShizukuModePref == null) {
            return;
        }
        mShizukuModePref.setSummary(ShizukuServerStarter.isShizukuAuthorized()
                ? R.string.shizuku_mode_status_on : R.string.shizuku_mode_status_off);
    }

    private void onShizukuBinderDead() {
        updateShizukuStatus();
        if (isAdded()) {
            UIUtils.displayLongToast(R.string.shizuku_disconnected);
        }
    }

    private void onShizukuModeClicked() {
        try {
            if (!Shizuku.pingBinder()) {
                displayShizukuNotDetectedDialog();
            } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                startShizukuModeSetup();
            } else {
                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE);
            }
        } catch (RuntimeException e) {
            // The Shizuku binder has died in between
            Log.e(TAG, e);
            displayShizukuNotDetectedDialog();
        }
    }

    private void displayShizukuNotDetectedDialog() {
        new MaterialAlertDialogBuilder(requireActivity())
                .setTitle(R.string.shizuku_not_detected)
                .setPositiveButton(R.string.install, (dialog, which) -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_URL)));
                    } catch (RuntimeException ignored) {
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void onShizukuPermissionResult(int requestCode, int grantResult) {
        if (requestCode != SHIZUKU_PERMISSION_REQUEST_CODE) {
            return;
        }
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            startShizukuModeSetup();
        } else {
            UIUtils.displayLongToast(R.string.shizuku_not_authorized);
            updateShizukuStatus();
        }
    }

    /**
     * Initializes the existing ADB mode. When the local server ({@code run_server}) is not
     * running, it is started as the shell user via Shizuku using the official command (the one
     * usually executed manually using {@code rish}), and then the existing initialization
     * logic of ADB mode is reused.
     */
    private void startShizukuModeSetup() {
        if (mShizukuSetupPending.get() || mModel.isModeOperationPending()) {
            // Another mode operation is already running
            return;
        }
        if (!ShizukuServerStarter.isShizukuAuthorized()) {
            updateShizukuStatus();
            UIUtils.displayLongToast(R.string.shizuku_not_authorized);
            return;
        }
        Context context = mActivity.getApplicationContext();
        mShizukuSetupPending.set(true);
        ThreadUtils.postOnBackgroundThread(() -> {
            int status;
            String error = null;
            try {
                if (!LocalServer.checkServerHealth(context)) {
                    ShizukuServerStarter.startServerViaShizuku();
                }
                // Same state source as a manual mode selection, i.e. Ops.setMode()
                Ops.setMode(Ops.MODE_ADB_OVER_TCP);
                status = Ops.init(context, true);
            } catch (Throwable e) {
                Log.e(TAG, e);
                status = Ops.STATUS_FAILURE;
                error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            }
            int finalStatus = status;
            String finalError = error;
            ThreadUtils.postOnMainThread(() -> {
                mShizukuSetupPending.set(false);
                handleShizukuSetupResult(finalStatus, finalError);
            });
        });
    }

    private void handleShizukuSetupResult(int status, @Nullable String error) {
        updateShizukuStatus();
        updateModeOfOpsSummary();
        if (status == Ops.STATUS_SUCCESS || !isAdded()) {
            return;
        }
        new MaterialAlertDialogBuilder(requireActivity())
                .setTitle(R.string.failed)
                .setMessage(getModeFailureReason(status, error))
                .setPositiveButton(R.string.close, null)
                .show();
    }

    @NonNull
    private CharSequence getModeFailureReason(int status, @Nullable String error) {
        if (error != null) {
            return getString(R.string.shizuku_start_server_failed, error);
        }
        switch (status) {
            case Ops.STATUS_FAILURE_SERVER_PROTOCOL:
                return getString(R.string.server_protocol_mismatch);
            case Ops.STATUS_FAILURE_SERVER_AUTHENTICATION:
                return getString(R.string.server_authentication_failed);
            case Ops.STATUS_FAILURE_SERVER_UNRESPONSIVE:
                return getString(R.string.server_unresponsive);
            case Ops.STATUS_FAILURE_SERVER_START:
                return getString(R.string.server_start_failed);
            case Ops.STATUS_FAILURE_ADB_NEED_MORE_PERMS:
                return getString(R.string.adb_incomplete_usb_debugging_message);
            default:
                return getString(R.string.failed_to_use_the_current_mode_of_operation);
        }
    }
}
