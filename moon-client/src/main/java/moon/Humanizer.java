package moon;

import java.util.Random;

/** Camera easing and placement rhythm. */
public final class Humanizer {
    public enum Style {
        RELAXED("Relaxed", 16f, 3.0f, 7, 11),
        NORMAL("Normal", 24f, 4.5f, 4, 7),
        FOCUSED("Focused", 34f, 7.0f, 2, 4);

        public final String label;
        final float maxTurn, accel;
        final int minDelay, maxDelay;

        Style(String label, float maxTurn, float accel, int minDelay, int maxDelay) {
            this.label = label; this.maxTurn = maxTurn; this.accel = accel;
            this.minDelay = minDelay; this.maxDelay = maxDelay;
        }
    }

    private final Random random = new Random();
    public Style style = Style.NORMAL;
    private float yawSpeed, pitchSpeed;
    private double pace = 1.0;

    public void reset() { yawSpeed = 0; pitchSpeed = 0; pace = 1.0; }

    public static float wrap(float degrees) {
        float d = degrees % 360f;
        if (d >= 180f) d -= 360f;
        if (d < -180f) d += 360f;
        return d;
    }

    private float ease(float speed, float error) {
        float wanted = Math.max(-style.maxTurn, Math.min(style.maxTurn, error * 0.38f));
        float change = Math.max(-style.accel, Math.min(style.accel, wanted - speed));
        float next = speed + change;
        if (Math.abs(next) > Math.abs(error)) next = error;
        return next;
    }

    /** Returns {yaw, pitch} one tick closer to the target. */
    public float[] turn(float yaw, float pitch, float targetYaw, float targetPitch) {
        yawSpeed = ease(yawSpeed, wrap(targetYaw - yaw));
        pitchSpeed = ease(pitchSpeed, targetPitch - pitch);
        return new float[] {yaw + yawSpeed, Math.max(-90f, Math.min(90f, pitch + pitchSpeed))};
    }

    /** Ticks to wait before a click. The pace drifts so speed changes gradually. */
    public int delay(boolean switchedItem, boolean fiddly, boolean newLayer) {
        pace = Math.max(0.7, Math.min(1.45, pace + random.nextGaussian() * 0.06));
        double ticks = style.minDelay + random.nextInt(style.maxDelay - style.minDelay + 1);
        if (fiddly) ticks += 3 + random.nextInt(4);
        if (switchedItem) ticks += 3 + random.nextInt(4);
        if (newLayer) ticks += 12 + random.nextInt(18);
        return (int) Math.max(1, Math.round(ticks * pace));
    }

    /** A spot on a block face that is not dead centre, in the range 0.22 to 0.78. */
    public double spot() {
        return Math.max(0.22, Math.min(0.78, 0.5 + random.nextGaussian() * 0.13));
    }
}
