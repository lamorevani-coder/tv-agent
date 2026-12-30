package org.tvagent.modules.seasonvar;

import android.content.Context;

import java.util.concurrent.ExecutorService;

/** Host of the module's screens (DESIGN-NEW.md §5.1-5.2): the slimmed
 *  SeasonvarActivity implements this; every screen (HomeScreen,
 *  CatalogScreen, ...) is a plain View built against it and knows
 *  nothing about the Activity itself.
 *
 *  Threading contract: io() runs blocking SeasonvarClient calls, the
 *  screen renders only inside post(); navigation methods and toast()
 *  are called on the UI thread. */
public interface ScreenHost {

    /** Context for building views and for LocalStore / SeasonvarClient. */
    Context ctx();

    /** Background executor for blocking relay calls. */
    ExecutorService io();

    /** Run on the UI thread. */
    void post(Runnable r);

    /** Open the details screen for this season page url. */
    void openSerial(String url);

    /** Navigate to the home screen (shelves, §3.1). */
    void goHome();

    /** Navigate to the catalog screen (§3.2). */
    void goCatalog();

    /** Navigate to the search screen (§3.3). */
    void goSearch();

    /** Navigate to the local "Мои сериалы" screen (§3.6). */
    void goMySeries();

    /** Short user-facing message. */
    void toast(String text);

    /** Session as the header shows it: «Гость» / «Аккаунт» / «Premium» —
     *  exactly the session value of the service status (§3.1). */
    String sessionLabel();

    /** Re-read the service status; done runs on the UI thread after the
     *  header/session label has been updated (also on failure). */
    void refreshSession(Runnable done);
}
