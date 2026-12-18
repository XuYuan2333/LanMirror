package com.xuyuan.lanmirror;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

import android.app.RemoteInput;

/**
 * Receives the 6-digit pairing code typed directly into the notification shade.
 */
public class PairingReplyReceiver extends BroadcastReceiver {
    static final String ACTION_REPLY = "com.xuyuan.lanmirror.action.PAIRING_REPLY";
    static final String KEY_CODE = "pairing_code";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null || !ACTION_REPLY.equals(intent.getAction())) return;
        Context app = context.getApplicationContext();
        String code = "";
        try {
            Bundle results = RemoteInput.getResultsFromIntent(intent);
            if (results != null) {
                CharSequence cs = results.getCharSequence(KEY_CODE);
                if (cs != null) code = cs.toString();
            }
        } catch (Throwable ignored) {
        }
        PairingAssistant.get(app).submitCode(code);
    }
}
