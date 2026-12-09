package io.github.boulea7.photoportal;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.SoundPool;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Plays the bundled scene scores after a visitor interacts with the foreground experience. */
public final class SceneAudio implements AutoCloseable {
    private static final float MUSIC_GAIN = 0.62f;
    private static final long CROSSFADE_MS = 650;
    private static final String[] CUES = {"grab", "release"};
    private static final AudioAttributes ATTRIBUTES = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build();

    private static final class Layer {
        final String scene;
        final MediaPlayer player = new MediaPlayer();
        boolean ready;
        float gain, previous, target;
        long since, duration;

        Layer(String scene) { this.scene = scene; }
    }

    private final Context context;
    private final SharedPreferences prefs;
    private final AudioManager manager;
    private final AudioFocusRequest focusRequest;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Layer> layers = new ArrayList<>();
    private final Map<String, Integer> cueIds = new HashMap<>();
    private final List<Integer> loadedCues = new ArrayList<>();
    private final int[] cueStreams = new int[4];
    private final Runnable updateVolumes = this::tick;
    private final Runnable checkIdle = this::releaseFocusIfIdle;
    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context ignored, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                unlocked = false;
                halt();
            }
        }
    };

    private String wanted, pendingCue;
    private SoundPool cues;
    private int cueIndex;
    private long lastCue;
    private float pendingPan, focusScale = 1;
    private boolean active = true, unlocked, closed, focused, interrupted;
    private volatile boolean muted;

    public SceneAudio(Context owner) {
        context = owner.getApplicationContext();
        prefs = context.getSharedPreferences("portal.audio", Context.MODE_PRIVATE);
        muted = prefs.getBoolean("muted", false);
        manager = context.getSystemService(AudioManager.class);
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(ATTRIBUTES)
                .setOnAudioFocusChangeListener(this::focusChanged, main).build();
        IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(noisy, filter, Context.RECEIVER_NOT_EXPORTED);
        else context.registerReceiver(noisy, filter);
    }

    private void dispatch(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) action.run();
        else main.post(action);
    }

    public void unlock() {
        dispatch(() -> {
            if (closed || unlocked || !active) return;
            unlocked = true;
            if (!muted) prepareCues();
            reconcile();
        });
    }

    public void setScene(String id) {
        dispatch(() -> {
            if (closed) return;
            wanted = "waterfall".equals(id) || "autumn".equals(id) || "snow".equals(id)
                    || "georgia".equals(id) ? id : null;
            reconcile();
        });
    }

    public boolean isMuted() { return muted; }

    public void setMuted(boolean value) {
        dispatch(() -> {
            if (closed || muted == value) return;
            muted = value;
            prefs.edit().putBoolean("muted", value).apply();
            if (value) stopCues();
            reconcile();
        });
    }

    public void setActive(boolean value) {
        dispatch(() -> {
            if (closed || active == value) return;
            active = value;
            if (value) reconcile();
            else halt();
        });
    }

    private boolean canPlay() { return !closed && active && unlocked && !muted && !interrupted; }

    private boolean requestFocus() {
        if (!focused && !interrupted && manager != null) {
            focused = manager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        }
        return focused;
    }

    private void abandon() {
        if ((focused || interrupted) && manager != null) manager.abandonAudioFocusRequest(focusRequest);
        focused = false;
        interrupted = false;
        focusScale = 1;
    }

    private void releaseFocusIfIdle() {
        if (layers.isEmpty() && (wanted == null || closed || !active || !unlocked || muted)
                && SystemClock.uptimeMillis() - lastCue >= 550) abandon();
    }

    private void focusChanged(int change) {
        if (closed || !active || (!focused && !interrupted)) return;
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            unlocked = false;
            halt();
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            interrupted = true;
            focused = false;
            stopPlayers();
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            focusScale = 0.22f;
            stopCues();
            tick();
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            focused = true;
            interrupted = false;
            focusScale = 1;
            tick();
            reconcile();
        }
    }

    private void reconcile() {
        if (!canPlay() || wanted == null) {
            crossfade(null, muted ? 80 : CROSSFADE_MS);
            releaseFocusIfIdle();
            return;
        }
        if (!requestFocus()) return;
        prepareCues();
        for (Layer layer : layers) {
            if (layer.scene.equals(wanted)) {
                if (layer.ready) crossfade(layer, CROSSFADE_MS);
                return;
            }
        }

        Layer incoming = new Layer(wanted);
        layers.add(incoming);
        try (AssetFileDescriptor file = open(incoming.scene)) {
            incoming.player.setAudioAttributes(ATTRIBUTES);
            incoming.player.setDataSource(file.getFileDescriptor(), file.getStartOffset(), file.getLength());
            incoming.player.setLooping(true);
            incoming.player.setVolume(0, 0);
            incoming.player.setOnErrorListener((player, what, extra) -> {
                failed(incoming);
                return true;
            });
            incoming.player.setOnPreparedListener(player -> {
                if (!layers.contains(incoming)) return;
                if (!canPlay() || !incoming.scene.equals(wanted)) {
                    drop(incoming);
                    releaseFocusIfIdle();
                    return;
                }
                incoming.ready = true;
                player.start();
                crossfade(incoming, CROSSFADE_MS);
            });
            incoming.player.prepareAsync();
        } catch (IOException | IllegalStateException e) {
            Log.w("SceneAudio", "Cannot prepare score " + incoming.scene, e);
            failed(incoming);
        }
    }

    private void failed(Layer layer) {
        drop(layer);
        if (layer.scene.equals(wanted)) {
            wanted = null;
            crossfade(null, CROSSFADE_MS);
        }
        releaseFocusIfIdle();
    }

    private AssetFileDescriptor open(String id) throws IOException {
        return context.getAssets().openFd("audio/" + id + ".m4a");
    }

    private void crossfade(Layer selected, long duration) {
        long now = SystemClock.uptimeMillis();
        for (int i = layers.size() - 1; i >= 0; i--) {
            Layer layer = layers.get(i);
            if (!layer.ready && layer != selected) {
                drop(layer);
                continue;
            }
            float target = layer == selected ? 1 : 0;
            if (layer.target == target && now + duration >= layer.since + layer.duration) continue;
            layer.previous = layer.gain;
            layer.target = target;
            layer.since = now;
            layer.duration = duration;
        }
        tick();
    }

    private void tick() {
        main.removeCallbacks(updateVolumes);
        boolean animating = false;
        long now = SystemClock.uptimeMillis();
        for (int i = layers.size() - 1; i >= 0; i--) {
            Layer layer = layers.get(i);
            if (!layer.ready) continue;
            float t = Math.min(1f, (float) (now - layer.since) / Math.max(1L, layer.duration));
            float smooth = t * t * (3 - 2 * t);
            layer.gain = (float) Math.sqrt((1 - smooth) * layer.previous * layer.previous
                    + smooth * layer.target * layer.target);
            if (t >= 1 && layer.target == 0) drop(layer);
            else {
                float volume = layer.gain * MUSIC_GAIN * focusScale;
                layer.player.setVolume(volume, volume);
                animating |= t < 1;
            }
        }
        if (animating) main.postDelayed(updateVolumes, 24);
        else releaseFocusIfIdle();
    }

    private void drop(Layer layer) {
        if (layers.remove(layer)) {
            layer.player.setOnPreparedListener(null);
            layer.player.setOnErrorListener(null);
            layer.player.release();
        }
    }

    private void prepareCues() {
        if (cues != null) return;
        cues = new SoundPool.Builder().setMaxStreams(4).setAudioAttributes(ATTRIBUTES).build();
        cues.setOnLoadCompleteListener((pool, id, status) -> {
            if (pool != cues || status != 0) return;
            loadedCues.add(id);
            if (pendingCue != null && Integer.valueOf(id).equals(cueIds.get(pendingCue))) {
                if (canPlay() && focused && SystemClock.uptimeMillis() - lastCue <= 150) playCue(id, pendingPan);
                pendingCue = null;
            }
        });
        for (String name : CUES) {
            try (AssetFileDescriptor file = open(name)) { cueIds.put(name, cues.load(file, 1)); }
            catch (IOException e) { Log.w("SceneAudio", "Cannot prepare cue " + name, e); }
        }
    }

    public void cue(String name, float pan) {
        dispatch(() -> {
            if (!canPlay() || !("grab".equals(name) || "release".equals(name))) return;
            long now = SystemClock.uptimeMillis();
            if (now - lastCue < 90 || !requestFocus()) return;
            prepareCues();
            Integer id = cueIds.get(name);
            if (id == null || id == 0) return;
            lastCue = now;
            pendingCue = null;
            float position = Float.isFinite(pan) ? Math.max(-1, Math.min(1, pan)) : 0;
            if (loadedCues.contains(id)) playCue(id, position);
            else { pendingCue = name; pendingPan = position; }
            main.removeCallbacks(checkIdle);
            main.postDelayed(checkIdle, 600);
        });
    }

    private void playCue(int id, float pan) {
        double angle = (1 + 0.32 * pan) * Math.PI / 4;
        float level = 0.72f * focusScale;
        cueStreams[cueIndex] = cues.play(id, level * (float) Math.cos(angle),
                level * (float) Math.sin(angle), 1, 0, 1);
        cueIndex = (cueIndex + 1) % cueStreams.length;
    }

    private void stopCues() {
        pendingCue = null;
        if (cues != null) for (int stream : cueStreams) if (stream != 0) cues.stop(stream);
    }

    private void stopPlayers() {
        main.removeCallbacks(updateVolumes);
        main.removeCallbacks(checkIdle);
        for (int i = layers.size() - 1; i >= 0; i--) drop(layers.get(i));
        stopCues();
    }

    private void halt() {
        stopPlayers();
        abandon();
    }

    @Override public void close() {
        dispatch(() -> {
            if (closed) return;
            closed = true;
            halt();
            context.unregisterReceiver(noisy);
            if (cues != null) { cues.release(); cues = null; }
        });
    }
}
