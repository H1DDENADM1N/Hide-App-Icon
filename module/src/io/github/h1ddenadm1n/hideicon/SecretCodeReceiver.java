package io.github.h1ddenadm1n.hideicon;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;

import io.github.h1ddenadm1n.hideicon.common.Prefs;

/**
 * Entry point from the dialer: listens for the secret code *#*#44332774266#*#*.
 * <p>
 * ColorOS sends android.provider.Telephony.SECRET_CODE with data android_secret_code://44332774266.
 * Flyme (SDK>25) calls TelephonyManager.sendDialerSpecialCode which broadcasts both
 * android.provider.Telephony.SECRET_CODE and android.telephony.action.SECRET_CODE with the
 * same data uri.
 */
public class SecretCodeReceiver extends BroadcastReceiver {

    private static final String TAG = "HideIcon";
    private static final String ACTION_SECRET_CODE = "android.provider.Telephony.SECRET_CODE";
    private static final String ACTION_TELEPHONY_SECRET_CODE = "android.telephony.action.SECRET_CODE";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) {
            return;
        }
        String action = intent.getAction();
        Uri data = intent.getData();
        boolean match = false;
        if (ACTION_SECRET_CODE.equals(action)) {
            match = data != null && Prefs.SECRET_CODE.equals(data.getHost());
        } else if (ACTION_TELEPHONY_SECRET_CODE.equals(action)) {
            match = data != null && (Prefs.SECRET_CODE.equals(data.getHost())
                    || Prefs.SECRET_CODE.equals(data.getSchemeSpecificPart()));
        }
        if (!match) {
            return;
        }
        Log.i(TAG, "secret code received via " + action);
        Intent open = new Intent(context, ConfigActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            context.startActivity(open);
        } catch (Throwable t) {
            Log.e(TAG, "start ConfigActivity failed", t);
        }
    }
}
