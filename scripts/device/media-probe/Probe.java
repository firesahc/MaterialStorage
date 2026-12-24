package me.gm.cleaner.test.mediaprobe;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.MediaStore.MediaColumns;
import android.system.Os;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** 仅操作当前测试包自己创建的随机条目。禁止通过命令行指定路径或 URI。 */
public final class Probe extends Instrumentation {
    private static final Uri DOWNLOADS = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    private static final String DIR = "Download/MCTest/";
    private static final String[] COLUMNS = {
        MediaColumns.DISPLAY_NAME, MediaColumns.RELATIVE_PATH, MediaColumns.OWNER_PACKAGE_NAME,
        MediaColumns.SIZE, MediaColumns.IS_PENDING, MediaColumns.DATA
    };
    private ContentResolver resolver;
    private String operation, name, stage;
    private Uri uri;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        operation = args == null ? "" : args.getString("case", "");
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            resolver = getTargetContext().getContentResolver();
            execute();
            result.putString("result", "completed");
        } catch (Exception error) {
            result.putString("result", "failed");
            result.putString("stage", stage);
            result.putString("error", error.toString());
        }
        snapshot("final");
        finish("completed".equals(result.getString("result")) ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    }

    private void execute() throws Exception {
        stage = "setup";
        SharedPreferences prefs = getTargetContext().getSharedPreferences("probe", 0);
        boolean pending = "pending".equals(operation);
        boolean seed = "seed".equals(operation);
        boolean overwrite = "overwrite".equals(operation);
        if (overwrite) {
            name = prefs.getString("name", null);
            if (name == null) throw new IOException("请先执行 seed");
            uri = Uri.parse(prefs.getString("uri", ""));
            snapshot("beforeOverwrite");
        } else {
            if (!pending && !seed && !"plain".equals(operation)) throw new IOException("未知 case");
            name = "mc-" + UUID.randomUUID() + ".txt";
            ContentValues values = new ContentValues();
            values.put(MediaColumns.DISPLAY_NAME, name);
            values.put(MediaColumns.MIME_TYPE, "text/plain");
            values.put(MediaColumns.RELATIVE_PATH, DIR);
            if (pending) values.put(MediaColumns.IS_PENDING, 1);
            stage = "insert";
            uri = resolver.insert(DOWNLOADS, values);
            if (uri == null) throw new IOException("insert 返回 null");
            snapshot("inserted");
        }
        stage = "verifyOwner";
        if (!inspect(new JSONObject())) throw new IOException("条目身份不匹配");
        if (overwrite) {
            stage = "verifySeed";
            if (!matches(payload("seed"))) throw new IOException("原文件与 seed 不一致");
        }
        byte[] bytes = payload(operation);
        stage = "open";
        try (OutputStream out = resolver.openOutputStream(uri, overwrite ? "wt" : "w")) {
            if (out == null) throw new IOException("open 返回 null");
            snapshot("opened");
            stage = "write";
            out.write(bytes);
            stage = "close";
        }
        snapshot("closed");
        if (pending) {
            stage = "publish";
            ContentValues publish = new ContentValues();
            publish.put(MediaColumns.IS_PENDING, 0);
            if (resolver.update(uri, publish, null, null) != 1) throw new IOException("发布失败");
        }
        stage = "readBack";
        if (!matches(bytes)) throw new IOException("写后读回内容不符");
        if (seed && !prefs.edit().putString("uri", uri.toString()).putString("name", name).commit())
            throw new IOException("无法保存 seed 身份");
    }

    private byte[] payload(String kind) {
        return (kind + "-" + name).getBytes(StandardCharsets.UTF_8);
    }

    private boolean matches(byte[] expected) throws IOException {
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) throw new IOException("无法读回");
            for (byte b : expected) if (in.read() != (b & 255)) return false;
            return in.read() == -1;
        }
    }

    private boolean inspect(JSONObject event) throws Exception {
        // 即使 insert 被拒或抛异常，也按随机名称查询可能残留的行。
        Bundle args = new Bundle();
        args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        if (uri == null) {
            args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, MediaColumns.DISPLAY_NAME + "=?");
            args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{name});
        }
        try (Cursor c = resolver.query(uri == null ? DOWNLOADS : uri, COLUMNS, args, null)) {
            if (c == null) throw new IOException("查询返回 null");
            event.put("rows", c.getCount());
            if (!c.moveToFirst()) return false;
            for (int i = 0; i < COLUMNS.length; i++)
                event.put(COLUMNS[i], c.isNull(i) ? JSONObject.NULL : c.getString(i));
            if (!c.isNull(5)) stat(event, "data", c.getString(5));
            return c.getCount() == 1 && name.equals(c.getString(0)) && DIR.equals(c.getString(1))
                    && getTargetContext().getPackageName().equals(c.getString(2));
        }
    }

    private void stat(JSONObject event, String key, String path) throws Exception {
        try {
            event.put(key + "Bytes", Os.stat(path).st_size);
        } catch (android.system.ErrnoException error) {
            event.put(key + "Errno", error.errno);
        }
    }

    private void snapshot(String point) {
        if (name == null) return;
        Bundle status = new Bundle();
        try {
            JSONObject event = new JSONObject().put("case", operation).put("point", point)
                    .put("uid", android.os.Process.myUid()).put("requested", DIR + name)
                    .put("uri", uri == null ? JSONObject.NULL : uri.toString());
            stat(event, "requested", new File(Environment.getExternalStorageDirectory(), DIR + name).getPath());
            try {
                if (inspect(event) && "overwrite".equals(operation) && "final".equals(point)) {
                    event.put("seedUnchanged", matches(payload("seed")));
                }
            } catch (Exception error) {
                event.put("observationError", error.toString());
            }
            status.putString("evidence", event.toString());
        } catch (Exception error) {
            status.putString("observationError", error.toString());
        }
        sendStatus(1, status);
    }
}
