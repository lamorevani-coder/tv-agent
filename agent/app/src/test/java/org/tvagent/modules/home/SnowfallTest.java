package org.tvagent.modules.home;

import static org.junit.Assert.*;
import java.util.Random;
import org.junit.Test;

public class SnowfallTest {
    @Test public void visibleActiveWinterSceneOnly() {
        for (int mode = 0; mode < 4; mode++) for (int flags = 0; flags < 16; flags++) {
            boolean running = Snowfall.allowMotion(mode, (flags & 1)!=0, (flags & 2)!=0,
                    (flags & 4)!=0, (flags & 8)!=0);
            assertEquals(mode < 2 && flags == 15, running);
        }
    }

    @Test public void noFrameRateDependentDriftOrEscapeFromBounds() {
        Random random = new Random(23);
        for (int i=0; i<232; i++) {
            Snowfall.Flake flake = new Snowfall.Flake(random, i);
            for (float time : new float[]{0f, .04f, 4f, 60f, 600f, 86400f}) {
                float x = flake.left(time,-14), y = flake.top(time);
                assertTrue(x >= -20 && x < 980);
                assertTrue(y >= -10 && y < 550);
            }
            float linear = (flake.top(1) - flake.top(0) + 560) % 560;
            assertEquals(flake.speed, linear, .001f);
            assertTrue(flake.size > 0 && flake.alpha > 0 && flake.alpha < 256);
        }
    }
}
