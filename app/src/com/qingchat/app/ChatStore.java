package com.qingchat.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/** 本地聊天历史：应用私有目录 JSON，原子写入；不保存任何令牌。 */
final class ChatStore {

    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private final File file;
    private final Object lock = new Object();

    ChatStore(File filesDir) {
        this.file = new File(filesDir, "chats.json");
    }

    List<Models.Conversation> load() {
        synchronized (lock) {
            if (!file.exists()) return new ArrayList<>();
            try {
                if (file.length() <= 0 || file.length() > MAX_BYTES) throw new IllegalStateException("bad size");
                byte[] data = new byte[(int) file.length()];
                int off = 0;
                try (FileInputStream in = new FileInputStream(file)) {
                    while (off < data.length) {
                        int n = in.read(data, off, data.length - off);
                        if (n < 0) break;
                        off += n;
                    }
                }
                if (off != data.length) throw new IllegalStateException("short read");
                return parse(new String(data, StandardCharsets.UTF_8));
            } catch (Exception e) {
                // 损坏的历史不阻塞启动；保留为 .corrupt 文件供排查，不记录内容。
                try {
                    Files.move(file.toPath(), new File(file.getParentFile(), "chats.corrupt.json").toPath(),
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (Exception ignored) {
                }
                return new ArrayList<>();
            }
        }
    }

    void saveJson(String json) {
        synchronized (lock) {
            File dir = file.getParentFile();
            if (dir != null && !dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            File tmp = new File(dir, "chats.json.tmp");
            try {
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(json.getBytes(StandardCharsets.UTF_8));
                    fos.flush();
                    try {
                        fos.getFD().sync();
                    } catch (Exception ignored) {
                    }
                }
                try {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (Exception atomicFailed) {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception ignored) {
                // 磁盘写入失败不应崩溃；内存中的对话仍可继续使用。
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    static String serialize(List<Models.Conversation> conversations) {
        JSONObject root = new JSONObject();
        try {
            root.put("version", 1);
            JSONArray arr = new JSONArray();
            if (conversations != null) {
                for (Models.Conversation c : conversations) {
                    JSONObject co = new JSONObject();
                    co.put("id", c.id);
                    co.put("title", c.title);
                    co.put("createdAt", c.createdAt);
                    co.put("updatedAt", c.updatedAt);
                    JSONArray msgs = new JSONArray();
                    for (Models.Message m : c.messages) {
                        JSONObject mo = new JSONObject();
                        mo.put("role", m.role);
                        mo.put("content", m.content == null ? "" : m.content);
                        if (m.isUser() && !m.photos.isEmpty()) mo.put("photos", new JSONArray(m.photos));
                        mo.put("status", Models.STATUS_STREAMING.equals(m.status) ? Models.STATUS_STOPPED : m.status);
                        mo.put("errorTitle", m.errorTitle == null ? "" : m.errorTitle);
                        mo.put("errorDetail", m.errorDetail == null ? "" : m.errorDetail);
                        mo.put("errorCode", m.errorCode == null ? "" : m.errorCode);
                        mo.put("requestId", m.requestId == null ? "" : m.requestId);
                        mo.put("recovery", m.recovery == null ? "" : m.recovery);
                        mo.put("createdAt", m.createdAt);
                        msgs.put(mo);
                    }
                    co.put("messages", msgs);
                    arr.put(co);
                }
            }
            root.put("conversations", arr);
        } catch (JSONException e) {
            throw new IllegalStateException("chat serialize failed", e);
        }
        return root.toString();
    }

    static List<Models.Conversation> parse(String json) {
        List<Models.Conversation> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(json);
            JSONArray arr = root.optJSONArray("conversations");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject co = arr.optJSONObject(i);
                if (co == null) continue;
                Models.Conversation c = new Models.Conversation();
                c.id = co.optString("id", "");
                if (c.id.isEmpty()) continue;
                c.title = co.optString("title", "新对话");
                if (c.title.trim().isEmpty()) c.title = "新对话";
                c.createdAt = co.optLong("createdAt", 0);
                c.updatedAt = co.optLong("updatedAt", c.createdAt);
                JSONArray msgs = co.optJSONArray("messages");
                if (msgs != null) {
                    for (int j = 0; j < msgs.length(); j++) {
                        JSONObject mo = msgs.optJSONObject(j);
                        if (mo == null) continue;
                        Models.Message m = new Models.Message();
                        m.role = mo.optString("role", Models.ROLE_USER);
                        if (!Models.ROLE_USER.equals(m.role) && !Models.ROLE_ASSISTANT.equals(m.role)) continue;
                        m.content = mo.optString("content", "");
                        JSONArray photos = mo.optJSONArray("photos");
                        if (m.isUser() && photos != null) {
                            for (int k = 0; k < Math.min(4, photos.length()); k++) {
                                String ref = photos.optString(k, "");
                                if (ref.matches("[0-9a-fA-F-]{36}\\.jpg")) m.photos.add(ref);
                            }
                        }
                        m.status = mo.optString("status", Models.STATUS_DONE);
                        if (Models.STATUS_STREAMING.equals(m.status)) m.status = Models.STATUS_STOPPED;
                        m.errorTitle = mo.optString("errorTitle", "");
                        m.errorDetail = mo.optString("errorDetail", "");
                        m.errorCode = mo.optString("errorCode", "");
                        m.requestId = mo.optString("requestId", "");
                        m.recovery = mo.optString("recovery", "");
                        m.createdAt = mo.optLong("createdAt", 0);
                        c.messages.add(m);
                    }
                }
                out.add(c);
            }
        } catch (Exception e) {
            return new ArrayList<>();
        }
        return out;
    }
}
