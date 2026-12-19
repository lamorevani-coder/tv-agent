package org.tvagent.modules.home;

import static org.junit.Assert.*;
import org.junit.Test;

public class HomeGridTest {
    @Test public void shortRowsNeverStealThePreferredColumn() {
        for (int n=1; n<=HomeGrid.COLS; n++) for (int i=0; i<HomeGrid.COLS; i++) {
            HomeGrid g = new HomeGrid();
            g.add(5,5);
            g.add(n,5);
            g.add(5,5);
            g.select(0,i);
            assertFalse(g.vertical(-1));
            assertTrue(g.vertical(1));
            assertEquals(Math.min(n-1,i),g.col);
            assertTrue(g.vertical(1));
            assertEquals(i,g.col);
            assertEquals(1,g.first);
            assertFalse(g.vertical(1));
            g.vertical(-1);
            g.vertical(-1);
            assertEquals(i,g.col);
            assertEquals(0,g.first);
        }
    }

    @Test public void wideCardsUseTheScreenAnchor() {
        HomeGrid g = new HomeGrid();
        g.add(5,5);
        g.add(8,3);
        g.add(5,5);
        g.select(0,3);
        g.vertical(1);
        assertEquals(2,g.col);
        g.vertical(-1);
        assertEquals(3,g.col);
        g.vertical(1);
        while (g.horizontal(1)) assertTrue(g.start(1)<=g.col && g.col<g.end(1));
        assertEquals(7,g.col);
        g.vertical(1);
        assertEquals(4,g.col);
        g.vertical(-1);
        assertEquals(7,g.col);
    }

    @Test public void noGapsOrOverflowAtAnyWidth() {
        for (int w=640; w<=3840; w++) for (int slots : new int[]{3,5}) {
            int sum=0;
            for (int i=0; i<slots; i++) {
                int width=HomeGrid.edge(w,i+1,slots)-HomeGrid.edge(w,i,slots);
                assertTrue(Math.abs(width-w/(double)slots)<1);
                sum+=width;
            }
            assertEquals(w,sum);
        }
    }
}
