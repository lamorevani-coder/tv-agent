package org.tvagent.modules.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.View;

import java.util.Random;

/** Original dusk landscape. Static display list, no bitmaps, network or animation loop. */
final class Horizon extends View {
    private static final Shader.TileMode CLAMP = Shader.TileMode.CLAMP;
    private final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG);

    Horizon(Context context) {
        super(context);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    private void solid(int color) {
        brush.setShader(null);
        brush.setColor(color);
    }

    private void wash(float top, float bottom, int... colors) {
        solid(0xffffffff);
        brush.setShader(new LinearGradient(0, top, 0, bottom, colors, null, CLAMP));
    }

    private void ridge(Canvas c, int seed, int color, float roughness, int... y) {
        Random random = new Random(seed);
        Path path = new Path();
        path.moveTo(0, 204);
        float pitch = 960f / (y.length - 1);
        for (int i = 1; i < y.length; i++) {
            float drift = 0;
            for (int j = 0; j < 40; j++) {
                drift = .76f * drift + (random.nextFloat() - .5f) * roughness;
                float t = j / 40f;
                path.lineTo((i - 1 + t) * pitch, y[i-1] + t * (y[i] - y[i-1]) + drift);
            }
        }
        path.lineTo(960, y[y.length-1]);
        path.lineTo(960, 204);
        path.close();
        solid(color);
        c.drawPath(path, brush);
    }

    @Override protected void onDraw(Canvas c) {
        c.save();
        c.scale(getWidth() / 960f, getHeight() / 540f);
        c.drawColor(0xff090e1b);
        wash(0, 200, 0xff172441, 0xff4a5690, 0xffc183a0, 0xffffc08e);
        c.drawRect(0, 0, 960, 204, brush);
        brush.setShader(new RadialGradient(643, 150, 210, 0xaaffab64, 0x00ff8262, CLAMP));
        c.drawRect(0, 0, 960, 204, brush);
        Random random = new Random(85);
        for (int i=0; i<85; i++) {
            solid(0x20ffffff + (random.nextInt(105) << 24));
            c.drawCircle(random.nextInt(960), random.nextInt(102), .25f+random.nextFloat()*.5f, brush);
        }
        solid(0xffffebbd);
        c.drawCircle(643, 139, 26, brush);
        ridge(c, 9, 0xffab7491, 3, 80,95,119,78,112,134,126,150,129,160,169,141,111,135,105,73,91);
        ridge(c, 7, 0xff775787, 4, 33,76,108,118,92,124,152,116,137,147,171,180,158,143,109,122,107);
        ridge(c, 2, 0xff403f70, 2, 76,100,121,124,155,136,157,138,169,176,185,196,183,163,151,121,84);
        ridge(c, 5, 0xff202c50, 2, 130,112,130,114,124,138,109,136,131,156,183,196,202,192,169,154,132);
        wash(204, 322, 0xffc88c99, 0xff595580, 0xff111c34);
        c.drawRect(0, 204, 960, 322, brush);
        for (int i=0; i<340; i++) {
            float y = random.nextFloat()*90;
            float x = 643 + (float)random.nextGaussian() * (12 + y*.75f);
            solid(i%3==0 ? 0x7affdda0 : 0x46ffe0bc);
            c.drawRect(x,204+y,x+1+random.nextFloat()*18,204.6f+y,brush);
        }
        Path shore = new Path();
        shore.moveTo(960, 127);
        shore.lineTo(840, 201);
        shore.lineTo(783, 214);
        shore.lineTo(883, 219);
        shore.lineTo(735, 242);
        shore.lineTo(960, 270);
        shore.close();
        solid(0xff111c36);
        c.drawPath(shore, brush);
        for (int x=841; x<960; x+=2) {
            float y = 201-(x-840)*.615f;
            float h = (6+random.nextFloat()*29)*(x-819)/120f;
            Path tree = new Path();
            tree.moveTo(x,y-h);
            tree.lineTo(x-h*.2f,y+4);
            tree.lineTo(x+h*.2f,y+4);
            tree.close();
            c.drawPath(tree,brush);
        }
        wash(197, 322, 0x00090e1b,0x99090e1b,0xff090e1b);
        c.drawRect(0,197,960,325,brush);
        brush.setShader(new LinearGradient(0,0,690,0,
                new int[]{0xff090e1b,0xe9121930,0xae141831,0x00141831},
                new float[]{0,.39f,.68f,1}, CLAMP));
        c.drawRect(0,0,960,326,brush);
        wash(0, 100, 0xb4081023, 0x00081023);
        c.drawRect(0,0,960,100,brush);
        wash(235, 335, 0x00090e1b,0xff090e1b);
        c.drawRect(0,235,960,340,brush);
        c.restore();
    }
}
