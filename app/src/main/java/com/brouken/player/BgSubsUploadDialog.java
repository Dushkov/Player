package com.brouken.player;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.OkHttpClient;

/** QR code for sending a subtitle file from a phone; asks the server every 2 s whether it has arrived. */
final class BgSubsUploadDialog {

    private static final long POLL_MS = 2000;

    private final Activity activity;
    private final OkHttpClient http;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private AlertDialog dialog;  // null when closed; UI thread only
    private int session;         // bumped on every open and close, so late answers are dropped

    BgSubsUploadDialog(Activity activity, OkHttpClient http) {
        this.activity = activity;
        this.http = http;
    }

    void show(BgSubsClient client, BgSubsClient.Upload upload, Runnable onReady, Runnable onCancel) {
        close();
        final int mine = session;

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER_HORIZONTAL);
        layout.setPadding(dp(24), dp(12), dp(24), 0);
        ImageView qr = new ImageView(activity);
        qr.setBackgroundColor(Color.WHITE);
        layout.addView(qr, new LinearLayout.LayoutParams(dp(220), dp(220)));
        TextView hint = new TextView(activity);
        hint.setText(R.string.bgsubs_upload_hint);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, dp(12), 0, 0);
        layout.addView(hint);

        dialog = new AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(R.string.bgsubs_upload_title)
                .setView(layout)
                .setNegativeButton(android.R.string.cancel, (d, w) -> {
                    close();
                    onCancel.run();
                })
                .setOnCancelListener(d -> {  // Back on the remote
                    close();
                    onCancel.run();
                })
                .create();
        dialog.setCanceledOnTouchOutside(false);
        dialog.show();

        executor.execute(() -> {
            byte[] png = BgSubsClient.fetchImage(upload.qr, http);
            Bitmap bitmap = png == null ? null : BitmapFactory.decodeByteArray(png, 0, png.length);
            handler.post(() -> {
                if (mine != session) {
                    return;
                }
                if (bitmap == null) {
                    hint.setText(R.string.bgsubs_upload_no_qr);
                } else {
                    qr.setImageBitmap(bitmap);
                }
            });
        });
        poll(mine, client, upload.token, hint, onReady);
    }

    private void poll(int mine, BgSubsClient client, String token, TextView hint, Runnable onReady) {
        handler.postDelayed(() -> {
            if (mine != session) {
                return;
            }
            executor.execute(() -> {
                boolean ready = false;
                boolean expired = false;
                try {
                    ready = client.uploadReady(token);
                } catch (BgSubsClient.BgSubsException e) {
                    // a network hiccup is worth another try; an expired code or a lost login is not
                    expired = e.kind == BgSubsClient.BgSubsException.Kind.NOT_FOUND
                            || e.kind == BgSubsClient.BgSubsException.Kind.UNAUTHORIZED;
                }
                final boolean done = ready;
                final boolean over = expired;
                handler.post(() -> {
                    if (mine != session || activity.isFinishing() || activity.isDestroyed()) {
                        return;
                    }
                    if (done) {
                        close();
                        onReady.run();
                    } else if (over) {
                        hint.setText(R.string.bgsubs_upload_expired);
                    } else {
                        poll(mine, client, token, hint, onReady);
                    }
                });
            });
        }, POLL_MS);
    }

    void close() {
        session++;
        if (dialog != null) {
            dialog.dismiss();
            dialog = null;
        }
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
