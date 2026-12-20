package org.tvagent.modules.home;

import static org.junit.Assert.*;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=30, manifest=Config.NONE)
public class HomeLayoutTest {
    private static Map<String,HomeLayout.Entry> apps() {
        Map<String,HomeLayout.Entry> m = new LinkedHashMap<>();
        for (int i=0; i<58; i++) {
            String id = "app.test"+i;
            m.put(id,new HomeLayout.Entry(id, i==1 ? "Ёлки" : "TV "+i));
        }
        return m;
    }

    @Test public void filterAndLocalOverrides() {
        String data = "{pins:['stale','app.test1','app.test1'],continue:[{package:'missing'}]}";
        HomeLayout layout = new HomeLayout(data, null);
        List<HomeLayout.Shelf> shelves = layout.shelves(apps(),"");
        assertEquals(1,shelves.size());
        assertEquals(1,shelves.get(0).items.size());
        assertEquals(3,layout.shelves(apps(),"",null,java.util.Collections.emptyList(),true).get(11).items.size());
        assertEquals(0,new HomeLayout(data,"[]").shelves(apps(),"").size());
        assertEquals(1,layout.shelves(apps(),"  елКи ").size());
        assertEquals("app.test1",layout.shelves(apps(),"елки").get(0).items.get(0).pkg);
        assertTrue(layout.shelves(apps(),"xxxxxxxxxx").isEmpty());
        assertTrue(layout.shelves(new LinkedHashMap<>(),"").isEmpty());
    }

    @Test public void moduleRowsRespectLocalPinsInstalledAppsAndSearch() throws Exception {
        HomeLayout layout = new HomeLayout("{}", "['app.test1']");
        JSONObject row = new JSONObject("{id:'shelf.sports',name:'Спорт',packages:['app.test2','missing','app.test2']}");
        List<HomeLayout.Shelf> shelves = layout.shelves(apps(), "",
                new JSONArray("['Мои','Быстрый доступ','Список']"), java.util.Collections.singletonList(row),false);
        assertEquals("Мои", shelves.get(0).title);
        assertEquals("shelf.sports", shelves.get(1).id);
        assertEquals(1, shelves.get(1).items.size());
        assertEquals("app.test2", shelves.get(1).items.get(0).pkg);
        assertEquals(2, shelves.size());
        assertEquals("Список", layout.shelves(apps(),"",new JSONArray("['A','B','Список']"),java.util.Collections.singletonList(row),true).get(0).title);
        assertEquals(1, layout.shelves(apps(), "елки", null, java.util.Collections.singletonList(row),false).size());
    }

    @Test public void invalidLayoutNeverReplacesValidOne() throws Exception {
        HomeModule module = new HomeModule(org.robolectric.RuntimeEnvironment.getApplication());
        JSONObject layout = new JSONObject().put("title","Мой дом");
        JSONObject args = new JSONObject().put("layout",layout);
        assertEquals(layout.toString().getBytes("UTF-8").length,
                module.handle("home.set_layout",args).getInt("bytes"));
        JSONArray many = new JSONArray();
        for (int i=0; i<33; i++) many.put("app.demo"+i);
        for (JSONObject bad : new JSONObject[]{new JSONObject().put("pins",many),
                new JSONObject().put("continue","not an array"),
                new JSONObject("{continue:[{package:'https://example.org'}]}"),
                new JSONObject().put("hint","a".repeat(33000))}) {
            assertThrows(Exception.class, () -> module.handle("home.set_layout",new JSONObject().put("layout",bad)));
            assertEquals(layout.toString(),module.layoutJson());
        }
        assertFalse(module.enabled());
        assertThrows(Exception.class, () -> module.handle("home.move",new JSONObject()));
        assertThrows(Exception.class, () -> module.handle("home.show",new JSONObject()));
    }
}
