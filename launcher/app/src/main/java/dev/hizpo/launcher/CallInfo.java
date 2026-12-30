package dev.hizpo.launcher;

import android.graphics.Bitmap;

import java.util.Objects;

/** What the call screens show. Immutable; the timer is drawn from talkingSince, not sent every second. */
final class CallInfo {
    static final int INCOMING = 0, OUTGOING = 1, ACTIVE = 2;

    final int phase;
    final String name, initials, number;
    final long talkingSince; // SystemClock.elapsedRealtime() when the call was answered, 0 before
    final boolean muted, onPhone, folded, night;
    final Bitmap photo;

    CallInfo(int phase, String name, String initials, String number, long talkingSince,
             boolean muted, boolean onPhone, boolean folded, boolean night) {
        this(phase, name, initials, number, talkingSince, muted, onPhone, folded, night, null);
    }

    CallInfo(int phase, String name, String initials, String number, long talkingSince,
             boolean muted, boolean onPhone, boolean folded, boolean night, Bitmap photo) {
        this.phase = phase;
        this.name = name != null ? name : "";
        this.initials = initials != null ? initials : "";
        this.number = number != null ? number : "";
        this.talkingSince = talkingSince;
        this.muted = muted;
        this.onPhone = onPhone;
        this.folded = folded;
        this.night = night;
        this.photo = photo;
    }

    /** The big line of the call screen. */
    String title() {
        return !name.isEmpty() ? name : !number.isEmpty() ? number : "Unknown number";
    }

    /** The line of the home screen's card. */
    String cardTitle() {
        return !name.isEmpty() ? name : !number.isEmpty() ? number : "Unknown number";
    }

    @Override public boolean equals(Object o) {
        if (!(o instanceof CallInfo)) return false;
        CallInfo c = (CallInfo) o;
        return phase == c.phase && talkingSince == c.talkingSince && muted == c.muted && onPhone == c.onPhone
                && folded == c.folded && night == c.night && name.equals(c.name) && number.equals(c.number)
                && initials.equals(c.initials) && Objects.equals(photo, c.photo);
    }

    @Override public int hashCode() {
        return Objects.hash(phase, name, initials, number, talkingSince, muted, onPhone, folded, night, photo);
    }
}
