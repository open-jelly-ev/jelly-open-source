package dev.jelly.cockpit;

import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/**
 * Painel nativo de mídia: metadata + capa + transport controls da
 * MediaSession ativa, via MediaSessionManager/MediaController. Depende do
 * notification listener habilitado (CockpitService.ensureMediaListener).
 */
public final class MusicPanelView extends LinearLayout {

    private final TextView title;
    private final TextView artist;
    private final ImageView art;
    private final Button play;
    private final Button enable;

    private MediaSessionManager msm;
    private ComponentName listenerComp;
    private MediaController ctrl;

    private final Handler ticker = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            poll();
            ticker.postDelayed(this, 1_500);
        }
    };

    private final MediaController.Callback ctrlCb = new MediaController.Callback() {
        @Override
        public void onMetadataChanged(MediaMetadata metadata) {
            update();
        }

        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            update();
        }
    };

    public MusicPanelView(Context ctx) {
        super(ctx);
        float d = ctx.getResources().getDisplayMetrics().density;
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER);
        setPadding((int) (16 * d), (int) (12 * d), (int) (16 * d), (int) (12 * d));

        listenerComp = new ComponentName(ctx, MusicNotificationListener.class);
        msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(HORIZONTAL);
        head.setGravity(Gravity.CENTER);
        art = new ImageView(ctx);
        int artSz = (int) (72 * d);
        head.addView(art, new LinearLayout.LayoutParams(artSz, artSz));

        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(VERTICAL);
        texts.setGravity(Gravity.CENTER_VERTICAL);
        texts.setPadding((int) (14 * d), 0, 0, 0);
        title = new TextView(ctx);
        title.setTextSize(16f);
        title.setTextColor(0xFFECEFF1);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setText("Música");
        artist = new TextView(ctx);
        artist.setTextSize(13f);
        artist.setTextColor(0xFF90A4AE);
        artist.setSingleLine(true);
        artist.setEllipsize(android.text.TextUtils.TruncateAt.END);
        artist.setText("nada tocando");
        texts.addView(title);
        texts.addView(artist);
        head.addView(texts, new LinearLayout.LayoutParams(
                0, LayoutParams.WRAP_CONTENT, 1f));
        addView(head);

        LinearLayout btns = new LinearLayout(ctx);
        btns.setOrientation(HORIZONTAL);
        btns.setGravity(Gravity.CENTER);
        btns.setPadding(0, (int) (12 * d), 0, 0);
        Button prev = transport(ctx, "◄◄");
        play = transport(ctx, "►");
        Button next = transport(ctx, "►►");
        btns.addView(prev);
        btns.addView(play);
        btns.addView(next);
        addView(btns);
        prev.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (ctrl != null) {
                    ctrl.getTransportControls().skipToPrevious();
                }
            }
        });
        play.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (ctrl == null) {
                    return;
                }
                PlaybackState st = ctrl.getPlaybackState();
                if (st != null && st.getState() == PlaybackState.STATE_PLAYING) {
                    ctrl.getTransportControls().pause();
                } else {
                    ctrl.getTransportControls().play();
                }
            }
        });
        next.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (ctrl != null) {
                    ctrl.getTransportControls().skipToNext();
                }
            }
        });

        enable = new Button(ctx);
        enable.setText("Permitir acesso a notificações");
        enable.setVisibility(GONE);
        addView(enable);
        enable.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                CockpitService.ensureMediaListener(getContext());
                poll();
            }
        });
    }

    private Button transport(Context ctx, String label) {
        Button b = new Button(ctx);
        b.setText(label);
        b.setTextSize(18f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins((int) (4 * ctx.getResources().getDisplayMetrics().density),
                0, (int) (4 * ctx.getResources().getDisplayMetrics().density), 0);
        b.setLayoutParams(lp);
        return b;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        ticker.post(tick);
    }

    @Override
    protected void onDetachedFromWindow() {
        ticker.removeCallbacks(tick);
        setController(null);
        super.onDetachedFromWindow();
    }

    /** Escolhe a session tocando (ou a primeira) e troca o controller. */
    private void poll() {
        List<MediaController> sessions;
        try {
            sessions = msm.getActiveSessions(listenerComp);
        } catch (SecurityException e) {
            enable.setVisibility(VISIBLE);
            return;
        } catch (Throwable t) {
            return;
        }
        enable.setVisibility(GONE);
        MediaController pick = null;
        if (sessions != null) {
            for (MediaController c : sessions) {
                PlaybackState st = c.getPlaybackState();
                if (pick == null) {
                    pick = c;
                }
                if (st != null && st.getState() == PlaybackState.STATE_PLAYING) {
                    pick = c;
                    break;
                }
            }
        }
        if (pick != ctrl) {
            setController(pick);
        }
        update();
    }

    private void setController(MediaController c) {
        if (ctrl != null) {
            try {
                ctrl.unregisterCallback(ctrlCb);
            } catch (Throwable t) {
                // já desregistrado
            }
        }
        ctrl = c;
        if (ctrl != null) {
            try {
                ctrl.registerCallback(ctrlCb);
            } catch (Throwable t) {
                // session morreu
            }
        }
    }

    private void update() {
        if (ctrl == null) {
            title.setText("Música");
            artist.setText("nada tocando");
            art.setImageDrawable(null);
            play.setText("►");
            return;
        }
        MediaMetadata md = ctrl.getMetadata();
        if (md != null) {
            CharSequence t = md.getText(MediaMetadata.METADATA_KEY_TITLE);
            CharSequence a = md.getText(MediaMetadata.METADATA_KEY_ARTIST);
            title.setText(t != null && t.length() > 0 ? t : "—");
            artist.setText(a != null && a.length() > 0 ? a : "");
            Bitmap bmp = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            if (bmp == null) {
                bmp = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
            }
            art.setImageBitmap(bmp);
        }
        PlaybackState st = ctrl.getPlaybackState();
        play.setText(st != null && st.getState() == PlaybackState.STATE_PLAYING
                ? "❚❚" : "►");
    }
}
