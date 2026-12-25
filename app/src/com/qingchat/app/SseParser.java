package com.qingchat.app;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;

/** 最小 SSE 解析器：支持 CRLF/LF、多行 data、注释与 event 字段；空行才分发事件。 */
final class SseParser {

    interface Listener {
        void onEvent(String event, String data) throws IOException;
    }

    static final int MAX_LINE_CHARS = 1_000_000;

    private SseParser() {
    }

    static void parse(Reader source, CancelToken cancel, Listener listener) throws IOException {
        BufferedReader reader = source instanceof BufferedReader
                ? (BufferedReader) source : new BufferedReader(source);
        StringBuilder data = new StringBuilder();
        String eventName = "";
        boolean firstLine = true;
        String line;
        while ((line = reader.readLine()) != null) {
            if (cancel != null && cancel.isCanceled()) return;
            if (firstLine && line.startsWith("﻿")) {
                line = line.substring(1);
            }
            firstLine = false;
            if (line.length() > MAX_LINE_CHARS) {
                throw new IOException("SSE 事件行过长");
            }
            if (line.isEmpty()) {
                if (data.length() > 0) {
                    int end = data.length();
                    if (end > 0 && data.charAt(end - 1) == '\n') data.setLength(end - 1);
                    String payload = data.toString();
                    data.setLength(0);
                    String evt = eventName;
                    eventName = "";
                    if (cancel != null && cancel.isCanceled()) return;
                    listener.onEvent(evt, payload);
                } else {
                    eventName = "";
                }
                continue;
            }
            if (line.charAt(0) == ':') continue;
            int colon = line.indexOf(':');
            String field;
            String value;
            if (colon < 0) {
                field = line;
                value = "";
            } else {
                field = line.substring(0, colon);
                value = line.substring(colon + 1);
                if (value.startsWith(" ")) value = value.substring(1);
            }
            if ("data".equals(field)) {
                data.append(value).append('\n');
            } else if ("event".equals(field)) {
                eventName = value;
            }
            // id / retry 字段对本应用无意义，忽略。
        }
        // 按 SSE 规范，EOF 时未以空行结束的半个事件不分发；调用方仍会因缺少 response.completed 判为中断。
    }
}
