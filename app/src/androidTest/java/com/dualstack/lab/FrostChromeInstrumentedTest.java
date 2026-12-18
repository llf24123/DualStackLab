package com.dualstack.lab;

import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.BySelector;
import androidx.test.uiautomator.Direction;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;
import androidx.test.uiautomator.Until;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class FrostChromeInstrumentedTest {
    private final Context ctx=InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final UiDevice device=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
    private final SharedPreferences main=ctx.getSharedPreferences("MainActivity",0);
    private final SharedPreferences appearance=ctx.getSharedPreferences("appearance",0);
    private final Map<String,Object> saved=new HashMap<>();
    private ActivityScenario<MainActivity> screen;
    private String mode,material;
    private Boolean wallpaperEnabled;
    private File root,last;

    @Before public void setUp() throws Exception {
        root=Files.createTempDirectory(ctx.getCacheDir().toPath(),"frost-chrome-").toFile();
        for(String key:new String[]{"left","right","home-left","home-right","filter-left","filter-right","sort-left","sort-right"})
            saved.put(key,main.getAll().get(key));
        mode=appearance.getString("mode",null);material=appearance.getString("material",null);
        if (appearance.contains(PersonalWallpaper.ENABLED)) {
            wallpaperEnabled = appearance.getBoolean(PersonalWallpaper.ENABLED, false);
        }
        SharedPreferences.Editor edit=main.edit();
        for(String side:new String[]{"left","right"})edit.putString(side,root.getPath()).putString("home-"+side,root.getPath())
                .remove("filter-"+side).remove("sort-"+side);
        edit.commit();
        for(int i=0;i<70;i++)assertTrue(new File(root,"item-"+i).mkdir());
        last=new File(root,"zz-final-folder");assertTrue(last.mkdir());
        appearance.edit().putString("mode","light").putString("material","frost")
                .putBoolean(PersonalWallpaper.ENABLED, false).commit();
        screen=ActivityScenario.launch(MainActivity.class);
        node(By.desc("左窗口文件列表").hasDescendant(By.text("item-0")));
    }
    @After public void tearDown() throws Exception {
        if(screen!=null)screen.close();
        var colors = appearance.edit().putString("mode",mode).putString("material",material);
        if (wallpaperEnabled == null) colors.remove(PersonalWallpaper.ENABLED);
        else colors.putBoolean(PersonalWallpaper.ENABLED, wallpaperEnabled);
        colors.commit();
        var edit=main.edit();
        for(var entry:saved.entrySet()){
            if(entry.getValue()==null)edit.remove(entry.getKey());
            else if(entry.getValue() instanceof String s)edit.putString(entry.getKey(),s);
            else if(entry.getValue() instanceof Integer n)edit.putInt(entry.getKey(),n);
        }
        edit.commit();if(root!=null)new FileStore(ctx).delete(FileStore.local(root));
    }

    @Test public void firstAndLastRowsClearTheGlassAndLastFolderOpens() {
        screen.onActivity(a->{
            ListView list=list(a);View first=list.getChildAt(0);assertNotNull(first);
            View path=(View)((View)ManualAlignmentInstrumentedTest.field(a,"title")).getParent();
            Rect top=bounds(path),item=bounds(first);
            assertEquals("Fresh directory starts with its parent row",0,list.getFirstVisiblePosition());
            assertTrue("Parent "+item+" must clear path "+top+"; measured inset "+list.getListPaddingTop(),item.top>=top.bottom);
            assertFloatingDock(a);
        });
        node(By.desc("左窗口文件列表")).scroll(Direction.DOWN, .75f);
        screen.onActivity(a -> {
            ListView list = list(a);
            assertTrue("The directory should scroll with the dock visible", list.getFirstVisiblePosition() > 0);
            assertFloatingDock(a);
            list.setSelection(list.getCount()-1);
        });
        UiObject2 pane=node(By.desc("左窗口文件列表").hasDescendant(By.text(last.getName())));
        Rect[] click={null};
        screen.onActivity(a->{
            ListView list=list(a);int position=list.getCount()-1;
            assertEquals(position,list.getLastVisiblePosition());View row=list.getChildAt(position-list.getFirstVisiblePosition());
            assertEquals(last.getName(),((FileStore.Node)list.getItemAtPosition(position)).name);
            Rect target=bounds(row),dock=bounds((View)ManualAlignmentInstrumentedTest.field(a,"actions"));
            assertTrue("The full last row must be above the floating dock: "+target+" / "+dock,target.bottom<=dock.top+1);
            click[0]=target;
        });
        assertTrue(pane.getVisibleBounds().contains(click[0].centerX(),click[0].centerY()));
        assertTrue(device.click(click[0].centerX(),click[0].centerY()));
        node(By.desc("双栈 Lab · "+last.getPath()));
    }

    @Test public void returningFromBottomScrollsParentClearOfGlassBeforePullRefresh() {
        node(By.desc("右窗口文件列表").hasDescendant(By.text("item-0")));
        screen.onActivity(a -> {
            for (String side : new String[]{"left", "right"}) {
                Object pane = ManualAlignmentInstrumentedTest.field(a, side);
                ListView list = (ListView) ManualAlignmentInstrumentedTest.field(pane, "list");
                ElasticRefreshLayout refresh = (ElasticRefreshLayout) ManualAlignmentInstrumentedTest.field(pane, "refresh");
                int page = (list.getHeight() - list.getListPaddingTop()) / 2;
                assertTrue(page > 0);
                for (int i = 0; i < list.getCount() && list.canScrollList(1); i++) list.scrollListBy(page);
                assertEquals(list.getCount() - 1, list.getLastVisiblePosition());
                for (int i = 0; i < list.getCount() && list.canScrollList(-1); i++) list.scrollListBy(-page);
                assertEquals(0, list.getFirstVisiblePosition());
                // Stop with the parent row underneath the floating path bar.
                int inset = list.getListPaddingTop();
                assertTrue(inset > 0);
                list.scrollListBy(inset);
                assertTrue(list.canScrollList(-1));
                dragDown(refresh, false);
                assertEquals(0, list.getFirstVisiblePosition());
                View parent = list.getChildAt(0);
                assertEquals(inset, parent.getTop());
                assertNull(list.getItemAtPosition(0));
                assertFalse(list.canScrollList(-1));
                dragDown(refresh, true);
            }
        });
    }

    private void dragDown(ElasticRefreshLayout refresh, boolean expectRefresh) {
        float x = refresh.getWidth() / 2f, y = refresh.getHeight() / 3f;
        long start = SystemClock.uptimeMillis();
        sendTouch(refresh, start, MotionEvent.ACTION_DOWN, x, y);
        try {
            for (int i = 0; i < 6; i++) {
                y += Ui.dp(ctx, 20);
                sendTouch(refresh, start, MotionEvent.ACTION_MOVE, x, y);
            }
            assertEquals("Pull refresh must wait for the full parent row", expectRefresh, refresh.isDragging());
        } finally {
            sendTouch(refresh, start, MotionEvent.ACTION_CANCEL, x, y);
        }
    }

    private void assertFloatingDock(MainActivity activity) {
        View dock = (View) ManualAlignmentInstrumentedTest.field(activity, "actions");
        Rect bar = bounds(dock);
        Rect window = bounds(activity.getWindow().getDecorView());
        assertTrue(bar.left > window.left && bar.right < window.right);
        assertTrue(bar.bottom < window.bottom && dock.getElevation() > 0);
        for (String side : new String[]{"left", "right"}) {
            View paneList = (View) ManualAlignmentInstrumentedTest.field(
                    ManualAlignmentInstrumentedTest.field(activity, side), "list");
            assertTrue("The scrolling viewport must end above the dock",
                    bounds(paneList).bottom <= bar.top - Ui.dp(ctx, 6));
        }
        Bitmap background = Bitmap.createBitmap(bar.width(), bar.height(), Bitmap.Config.ARGB_8888);
        try {
            dock.getBackground().draw(new Canvas(background));
            int center = bar.width() / 2;
            for (int y : new int[]{bar.height() / 4, bar.height() / 2, bar.height() * 3 / 4}) {
                assertEquals("The dock has a uniform opaque surface", Ui.PANEL, background.getPixel(center, y));
            }
        } finally {
            background.recycle();
        }
    }

    @Test public void verticalDragSwitchesPaneBeforeTheFingerIsLifted() {
        node(By.desc("右窗口文件列表").hasDescendant(By.text("item-0")));
        screen.onActivity(activity -> {
            Object left = ManualAlignmentInstrumentedTest.field(activity, "left");
            Object right = ManualAlignmentInstrumentedTest.field(activity, "right");
            View refresh = (View) ManualAlignmentInstrumentedTest.field(right, "refresh");
            float x = refresh.getWidth() / 2f;
            float y = Ui.dp(ctx, 175);
            long start = SystemClock.uptimeMillis();
            sendTouch(refresh, start, MotionEvent.ACTION_DOWN, x, y);
            assertSame(left, ManualAlignmentInstrumentedTest.field(activity, "active"));
            try {
                sendTouch(refresh, start, MotionEvent.ACTION_MOVE, x, y - Ui.dp(ctx, 48));
                assertSame(right, ManualAlignmentInstrumentedTest.field(activity, "active"));
            } finally {
                sendTouch(refresh, start, MotionEvent.ACTION_CANCEL, x, y - Ui.dp(ctx, 48));
            }
        });
    }

    private static void sendTouch(View view, long start, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0);
        try {
            view.dispatchTouchEvent(event);
        } finally {
            event.recycle();
        }
    }

    @Test public void overflowIsAnchoredAndDismissesWithoutNavigating() {
        Rect anchor=node(By.desc("更多操作")).getVisibleBounds();node(By.desc("更多操作")).click();
        UiObject2 menu=node(By.desc("更多操作列表"));Rect popup=menu.getVisibleBounds();
        assertTrue("Menu should sit under its button: "+anchor+" / "+popup,popup.top>=anchor.centerY());
        assertTrue("Menu edge should align with the button",Math.abs(popup.right-anchor.right)<=Ui.dp(ctx,24));
        Rect[] window={null};screen.onActivity(a->{
            window[0]=bounds(a.getWindow().getDecorView());
            Dialog dialog=(Dialog)ManualAlignmentInstrumentedTest.field(a,"frostMore");assertTrue(dialog.isShowing());
            ViewGroup content=(ViewGroup)dialog.getWindow().findViewById(android.R.id.content);
            ArrayList<String> commands=new ArrayList<>();collectCommands(content,commands);
            Set<String> expected = Set.of("搜索", "反选当前列表", "过滤", "排序方式", "隐藏文件",
                    "添加书签", "设为首页", "交换窗口", "按条件选择", "比较另一窗口", "目录占用排行", "重复文件查找", "传输日志");
            assertEquals("Every local file action must be offered",expected,new HashSet<>(commands));
            assertEquals("Commands must not appear twice",expected.size(),commands.size());
        });
        assertTrue("Nonmodal-looking surface still needs an outside touch target",popup.left>window[0].left+Ui.dp(ctx,16));
        assertTrue(device.click((window[0].left+popup.left)/2,popup.centerY()));
        assertTrue(device.wait(Until.gone(By.desc("更多操作列表")),5000));
        node(By.desc("双栈 Lab · "+root.getPath()));
        node(By.desc("更多操作")).click();node(By.desc("更多操作列表"));device.pressBack();
        assertTrue(device.wait(Until.gone(By.desc("更多操作列表")),5000));
        node(By.desc("更多操作")).click();
        node(By.desc("隐藏文件")).click();
        node(By.text("不显示隐藏文件"));
        device.pressBack();
        node(By.desc("更多操作"));
    }

    @Test public void overflowRimStaysAtTheWindowEdgeWhileCommandsScroll() {
        node(By.desc("更多操作")).click();
        node(By.desc("更多操作列表"));
        screen.onActivity(activity -> {
            Dialog dialog = (Dialog) ManualAlignmentInstrumentedTest.field(activity, "frostMore");
            var window = dialog.getWindow();
            window.setLayout(window.getAttributes().width, Ui.dp(ctx, 300));
        });
        device.waitForIdle();
        screen.onActivity(activity -> {
            Dialog dialog = (Dialog) ManualAlignmentInstrumentedTest.field(activity, "frostMore");
            ViewGroup content = dialog.findViewById(android.R.id.content);
            ArrayList<View> found = new ArrayList<>();
            content.findViewsWithText(found, "更多操作列表", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
            ScrollView scroll = (ScrollView) found.get(0);
            int maxScroll = scroll.getChildAt(0).getHeight() - scroll.getHeight();
            assertTrue("Fixture requires a scrolling menu", maxScroll > 0);
            Bitmap pixels = Bitmap.createBitmap(content.getWidth(), content.getHeight(), Bitmap.Config.ARGB_8888);
            try {
                for (int offset : new int[]{0, maxScroll / 2, maxScroll, 0}) {
                    scroll.scrollTo(0, offset);
                    assertEquals(offset, scroll.getScrollY());
                    pixels.eraseColor(Color.TRANSPARENT);
                    content.draw(new Canvas(pixels));
                    int height = pixels.getHeight();
                    assertTrue("Bottom rim moved into the commands at scrollY=" + offset,
                            hasLightRim(pixels, height - 1));
                    for (int y = Ui.dp(ctx, 30); y < height - Ui.dp(ctx, 30); y++) {
                        assertFalse("A second rim crossed the menu at y=" + y + ", scrollY=" + offset,
                                hasLightRim(pixels, y));
                    }
                }
            } finally {
                pixels.recycle();
            }
        });
    }

    private static boolean hasLightRim(Bitmap pixels, int y) {
        int hits = 0;
        // The translucent stroke may be composited directly over dark glyphs at the viewport edge.
        for (int i = 2; i <= 10; i++) {
            int color = pixels.getPixel(pixels.getWidth() * i / 12, y);
            if (Color.alpha(color) >= 140 && Math.min(Color.red(color), Math.min(Color.green(color), Color.blue(color))) >= 190)
                hits++;
        }
        return hits >= 8;
    }

    private UiObject2 node(BySelector selector){UiObject2 v=device.wait(Until.findObject(selector),6000);assertNotNull(selector.toString(),v);return v;}
    private static ListView list(MainActivity a){return (ListView)ManualAlignmentInstrumentedTest.field(ManualAlignmentInstrumentedTest.field(a,"left"),"list");}
    private static Rect bounds(View v){int[] at=new int[2];v.getLocationOnScreen(at);return new Rect(at[0],at[1],at[0]+v.getWidth(),at[1]+v.getHeight());}
    private static void collectCommands(View v,ArrayList<String> out){
        if(v.isClickable()&&v.isFocusable()&&v.getContentDescription()!=null&&!(v instanceof android.widget.ScrollView))out.add(v.getContentDescription().toString());
        if(v instanceof ViewGroup g)for(int i=0;i<g.getChildCount();i++)collectCommands(g.getChildAt(i),out);
    }
}
