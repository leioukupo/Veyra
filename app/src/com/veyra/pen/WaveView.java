package com.veyra.pen;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

import java.util.Arrays;

/** Simple bar waveform driven by amplitude samples. */
public class WaveView extends View {

    private static final int BARS = 48;
    private final int[] ring = new int[BARS];
    private int idx;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public WaveView(Context ctx) {
        super(ctx);
        paint.setColor(0xFF4CC2FF);
        setLayerType(LAYER_TYPE_SOFTWARE, null);
    }

    public void push(int v) {
        ring[idx++ % BARS] = Math.min(v, 4000);
        invalidate();
    }

    public void clear() {
        Arrays.fill(ring, 0);
        idx = 0;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        float w = getWidth();
        float h = getHeight();
        float bw = w / BARS;
        float mid = h / 2f;
        for (int i = 0; i < BARS; i++) {
            int v = ring[(idx + i) % BARS];
            float bh = Math.max(2, h * 0.9f * Math.min(1f, v / 3000f) / 2f);
            c.drawRect(i * bw + 1, mid - bh, (i + 1) * bw - 1, mid + bh, paint);
        }
    }
}
