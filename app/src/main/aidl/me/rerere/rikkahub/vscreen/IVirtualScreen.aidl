package me.rerere.rikkahub.vscreen;

import android.view.Surface;

interface IVirtualScreen {
    int createDisplay(in Surface surface, int width, int height, int dpi);
    void releaseDisplay(int displayId);
    // r15: current logical rotation (0..3) for upright frame handling
    int getDisplayRotation(int displayId);
    // r15: read accessibility node tree of our virtual display (Mika ScreenInspect port)
    String inspectDisplay(int displayId);
    String inspectFocus(int displayId);
    // r8: task-level launch with main-screen occupancy guard (0 ok / 1 in use on main / 2 not found / 3 error)
    int startApp(int displayId, String packageName);
    // r8: move app tasks to the back of the main screen, then release; returns a summary line
    String finishDisplay(int displayId, int handoffFlags);
    // r9: diagnostics - all tasks on all displays (display/task/pkg/visible/top), no session needed
    String listTasks();
    void pokeDisplay(int displayId);
    // r41 #12: virtual display power state (Display.STATE_*) and best-effort wake before input
    int getDisplayState(int displayId);
    int wakeDisplay(int displayId);
    // false: the display shares the main screen's power group and sleeps together with it
    boolean hasOwnDisplayGroup(int displayId);
    boolean injectTap(int displayId, int x, int y);
    boolean injectStroke(int displayId, in int[] xs, in int[] ys, in long[] times);
    boolean injectKey(int displayId, int keyCode, String packageName);
    boolean injectCtrlV(int displayId, String packageName);
    boolean injectText(int displayId, String text, String packageName);
    String exec(in String[] cmd);
}