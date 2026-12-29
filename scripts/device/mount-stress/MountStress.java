import android.os.Process;
import org.json.JSONObject;

public final class MountStress {
    private static native String transact(String[] sources, String[] targets);
    private static native int churn();
    private static native int forkCount();
    private static volatile boolean running = true;
    private static volatile int collections, descriptors;
    private static volatile byte[] payload;

    private static void gcWork() {
        while (running) {
            for (int i = 0; i < 16; ++i) payload = new byte[16384];
            System.gc();
            ++collections;
            try { Thread.sleep(2); } catch (InterruptedException e) { return; }
        }
    }

    private static void fdWork() {
        while (running) {
            int count = churn();
            if (count < 0) throw new IllegalStateException("opendir/closedir failed");
            descriptors += count;
        }
    }

    private static void invalidPlans() throws Exception {
        String valid = "/storage/emulated/0/ProbeA";
        String[] one = {valid};
        String longPath = "/storage/" + new String(new char[4096]).replace('\0', 'x');
        String[][] sources = {{"/storage/"}, one, {valid + "\0suffix"}, one,
                {longPath}, one, {valid, valid}, null, one, {null}};
        String[][] targets = {one, {valid + "/"}, one, {null}, one, {},
                {valid, "/storage/../outside"}, one, null, one};
        for (int i = 0; i < sources.length; ++i) {
            int before = forkCount();
            String status = transact(sources[i], targets[i]);
            int forks = forkCount() - before;
            JSONObject row = new JSONObject(status);
            row.put("iteration", i).put("plan", "invalid").put("forkCalls", forks);
            System.out.println(row);
            System.out.flush();
        }
    }

    public static void main(String[] args) throws Exception {
        if (Process.myUid() != 2000) throw new IllegalStateException("adb shell UID required");
        System.load(args[0]);
        if (args[3].equals("invalid")) {
            invalidPlans();
            return;
        }
        int iterations = Integer.parseInt(args[1]);
        boolean gc = args[2].equals("gc") || args[2].equals("both");
        boolean fd = args[2].equals("fd") || args[2].equals("both");
        String[] empty = {};
        String[] sources = {"/storage/emulated/0/ProbeA", "/storage/emulated/0/ProbeA"};
        String[] targets = {"/storage/emulated/0/ProbeB", "/storage/emulated/0/ProbeB"};
        Thread gcThread = new Thread(MountStress::gcWork, "ProbeGC");
        Thread fdThread = new Thread(MountStress::fdWork, "ProbeFD");
        if (gc) gcThread.start();
        if (fd) fdThread.start();
        try {
            Thread.sleep(100);
            for (int i = 0; i < iterations; ++i) {
                boolean rules = args[3].equals("rules") || (args[3].equals("both") && i % 2 == 1);
                long before = System.nanoTime();
                String status = transact(rules ? sources : empty, rules ? targets : empty);
                long elapsedUs = (System.nanoTime() - before) / 1000;
                if (status == null) throw new IllegalStateException("cannot verify probe identity");
                JSONObject row = new JSONObject(status);
                row.put("iteration", i).put("plan", rules ? "rules" : "empty")
                        .put("pressure", args[2]).put("gcRequests", collections)
                        .put("fdCycles", descriptors).put("wallUs", elapsedUs);
                System.out.println(row);
                System.out.flush();
                if (!row.getBoolean("success")) break;
            }
        } finally {
            running = false;
            gcThread.join();
            fdThread.join();
        }
        if ((gc && collections == 0) || (fd && descriptors == 0)) {
            throw new IllegalStateException("requested pressure missing");
        }
    }
}
