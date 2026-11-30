import android.content.ComponentName;
import android.os.IBinder;
import java.lang.reflect.Method;

/**
 * Sets a live wallpaper by calling the system wallpaper service directly. Run as root on a test
 * emulator (root is allowed SET_WALLPAPER_COMPONENT):
 *   CLASSPATH=/data/local/tmp/setwp.dex app_process / SetWp com.gifwall/.GifWallpaperService
 */
public class SetWp {
    public static void main(String[] args) throws Exception {
        ComponentName cn = ComponentName.unflattenFromString(args[0]);
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder b = (IBinder) sm.getMethod("getService", String.class).invoke(null, "wallpaper");
        Object wm = Class.forName("android.app.IWallpaperManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, b);
        for (Method m : wm.getClass().getMethods()) {
            if (m.getName().startsWith("setWallpaperComponent")) System.out.println("has " + m);
        }
        Method simple = wm.getClass().getMethod("setWallpaperComponent", ComponentName.class);
        simple.invoke(wm, cn);
        System.out.println("set " + cn.flattenToShortString());
    }
}
