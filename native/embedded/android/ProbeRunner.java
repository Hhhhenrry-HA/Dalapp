package dalapp.probe;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;
import java.io.File;

/** Isolated instrumentation package. No activity, permissions or production app dependency. */
public final class ProbeRunner extends Instrumentation {
    private Bundle args;
    @Override public void onCreate(Bundle args) {
        this.args = args;
        start();
    }
    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            File dir = getTargetContext().getFilesDir();
            String step = args.getString("step", "journey");
            if (step.equals("journey")) {
                NativeProbe.verify(dir);
            } else {
                int point = Integer.parseInt(args.getString("point"));
                if (step.equals("interrupt")) {
                    result.putInt("worker", android.os.Process.myPid());
                    sendStatus(1, result);
                    NativeProbe.restart(dir.getAbsolutePath(), point, false);
                    throw new AssertionError("worker did not exit");
                }
                if (!step.equals("verify")) throw new IllegalArgumentException();
                NativeProbe.restart(dir.getAbsolutePath(), point, true);
                result.putInt("point", point);
            }
            result.putInt("pid", android.os.Process.myPid());
            result.putBoolean("passed", true);
            finish(Activity.RESULT_OK, result);
        } catch (Throwable failure) {
            result.putString("error", android.util.Log.getStackTraceString(failure));
            finish(Activity.RESULT_CANCELED, result);
        }
    }
}
