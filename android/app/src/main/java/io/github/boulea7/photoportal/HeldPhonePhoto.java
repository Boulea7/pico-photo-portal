package io.github.boulea7.photoportal;

import org.json.JSONObject;

/** Keeps the hand's current object stable while a sender replaces its selected photo. */
final class HeldPhonePhoto {
    static final class Frame {
        PortalPhoto photo;
        long seq;
        JSONObject state;
        String note = "照片已收到", sample;

        Frame(PortalPhoto photo, long seq, JSONObject state) {
            this.photo = photo;
            this.seq = seq;
            this.state = state;
        }
    }

    private boolean held;
    private Frame queued;

    void hold() { held = true; }
    boolean held() { return held; }
    boolean defer(Frame frame) {
        if (!held) return false;
        queued = frame;
        return true;
    }
    Frame pending(String id) { return queued != null && id.equals(queued.photo.remoteId) ? queued : null; }
    Frame release() {
        held = false;
        Frame next = queued;
        queued = null;
        return next;
    }
}
