package com.qingchat.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * 离线回归测试：ApiClient.reasoningLevels、ApiClient.buildResponsesBody 与 Models.ModelInfo.resolveEffort。
 * 不访问网络、不读取账号、不触碰设备，仅做纯 JVM 断言。
 */
public class ReasoningTest {

    private interface TestBody {
        void run() throws Exception;
    }

    private static int passed = 0;
    private static int failed = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) {
        run("reasoningLevels: string/object entries, trim, invalid skip, dedupe", ReasoningTest::testReasoningLevelsParsing);
        run("reasoningLevels: supported_reasoning_efforts fallback and precedence", ReasoningTest::testReasoningLevelsFallback);
        run("resolveEffort: explicit none, every level, invalid/null/empty", ReasoningTest::testResolveEffort);
        run("buildResponsesBody: empty/invalid choice follows model default", ReasoningTest::testEmptyOrInvalidChoiceFollowsModel);
        run("buildResponsesBody: explicit none and every supported level", ReasoningTest::testExplicitNoneAndAllLevels);
        run("buildResponsesBody: no search/tool fields and minimal schema", ReasoningTest::testNoSearchToolsOrForbiddenFields);
        run("buildResponsesBody: preserves original messages in order", ReasoningTest::testPreservesMessagesAndOrder);
        run("buildResponsesBody: different models have different support ranges", ReasoningTest::testDifferentModelSupportRanges);
        run("buildResponsesBody: structure, types, slug and deterministic repeats", ReasoningTest::testBodyStructureAndDeterminism);
        run("weekly percentage, expiry, and mixed windows", ReasoningTest::testQuota);
        run("weekly official page: percent bounds, seven-day and millisecond reset", ReasoningTest::testOfficialPageQuota);
        run("weekly validation: nested limitId, wrong times, ambiguous windows", ReasoningTest::testQuotaValidation);
        run("photo messages and persisted history", ReasoningTest::testPhotos);

        System.out.println();
        System.out.println("checks passed: " + passed + ", failed: " + failed);
        if (failed > 0) {
            for (String f : failures) {
                System.out.println("FAILED: " + f);
            }
            throw new AssertionError(failed + " check(s) failed");
        }
        System.out.println("PASS ReasoningTest (" + passed + " checks)");
    }

    private static void testQuota() throws Exception {
        long now = 1800000000000L;
        java.util.Map<String, String> headers = new java.util.HashMap<>();
        headers.put("x-codex-primary-window-minutes", "300");
        headers.put("x-codex-primary-used-percent", "45");
        check(WeeklyQuota.fromHeaders(headers::get, now) == null, "ignore 5-hour window");
        headers.put("x-codex-secondary-window-minutes", "10080");
        headers.put("x-codex-secondary-used-percent", "15");
        headers.put("x-codex-secondary-reset-at", "1800003600");
        WeeklyQuota q = WeeklyQuota.fromHeaders(headers::get, now);
        eq(q.remaining(), "85%", "actual remaining from used");
        eq(q.resetMs, now + 3600000L, "convert seconds to milliseconds");
        check(WeeklyQuota.restore(q.save(), now + 3600000L) == null, "discard reset week");
        eq(WeeklyQuota.restore(q.save(), now + 500L).remaining(),"85%","cached week");
        for (String bad : Arrays.asList("NaN", "-1", "101", "?", "Infinity")) {
            headers.put("x-codex-secondary-used-percent", bad);
            check(WeeklyQuota.fromHeaders(headers::get, now) == null, "invalid quota");
        }
        JSONObject event = new JSONObject().put("rate_limits",new JSONObject().put("primary",
                new JSONObject().put("window_minutes",10080).put("used_percent",99.95)));
        eq(WeeklyQuota.fromEvent(event, now).remaining(),"<0.1%","avoid rounding to empty");
        event.put("metered_limit_name","not-the-main-quota");
        check(WeeklyQuota.fromEvent(event, now) == null,"ignore alternate meter");
        check(WeeklyQuota.fromEvent(new JSONObject(),now)==null,"no fabricated quota");
        JSONObject codex = new JSONObject().put("rateLimits", new JSONObject().put("secondary",
                new JSONObject().put("windowDurationMins",10080).put("usedPercent",25).put("resetsAt",1800003600L)));
        WeeklyQuota camel = WeeklyQuota.fromEvent(codex, now);
        eq(camel.consumed(), "25%", "account/rateLimits/read used");
        eq(camel.remaining(), "75%", "account/rateLimits/read remaining");
        eq(camel.resetMs, now + 3600000L, "camelCase reset");
        WeeklyQuota previous = WeeklyQuota.fromOfficialPage(72.5, now+3600000L, now);
        WeeklyQuota recent = WeeklyQuota.fromOfficialPage(72.5, now+3600000L, now+200L);
        check(WeeklyQuota.fresher(recent,previous)==recent,"late snapshot cannot replace newer one");
        check(WeeklyQuota.fresher(previous,recent)==recent,"a more recent snapshot wins");
        check(WeeklyQuota.fresher(previous,null)==previous,"missing headers do not clear valid data");
        WeeklyQuota partial = WeeklyQuota.fromEvent(new JSONObject().put("rate_limits",new JSONObject().put("secondary",
                new JSONObject().put("window_minutes",10080).put("used_percent",28))),now+5000L);
        eq(WeeklyQuota.fresher(previous,partial).resetMs,previous.resetMs,"keep known reset when next reading omits it");
    }

    private static JSONObject weeklyItem(double used, long resetMs) throws Exception {
        return new JSONObject().put("window_minutes", 10080).put("used_percent", used)
                .put("resets_at", resetMs);
    }

    private static WeeklyQuota readEventSecondary(JSONObject item, long now) throws Exception {
        JSONObject event = new JSONObject().put("rate_limits", new JSONObject().put("secondary", item));
        return WeeklyQuota.fromEvent(event, now);
    }

    // ---------------------------------------------------------------------
    // 手机官方页面读数：只接收 0-100 的有限剩余比例 + 毫秒时间、未过期且在七天内的重置时间
    // ---------------------------------------------------------------------
    private static void testOfficialPageQuota() throws Exception {
        long observed = 1800000000000L;
        long week = 7L * 24 * 60 * 60 * 1000;

        WeeklyQuota page = WeeklyQuota.fromOfficialPage(72.5, observed + 3600000L, observed);
        check(page != null, "valid page reading accepted");
        if (page != null) {
            eq(page.remaining(), "72.5%", "page remaining");
            eq(page.consumed(), "27.5%", "page used derived from remaining");
            eq(page.resetMs, observed + 3600000L, "page reset kept in milliseconds");
            eq(page.observedMs, observed, "page observation time kept");
            WeeklyQuota restored = WeeklyQuota.restore(page.save(), observed + 60000L);
            check(restored != null, "page reading restores before reset");
            if (restored != null) eq(restored.remaining(), "72.5%", "restored page remaining");
            check(WeeklyQuota.restore(page.save(), observed + 3600000L) == null, "page reading expires at reset");
        }

        WeeklyQuota empty = WeeklyQuota.fromOfficialPage(0, observed + 1000L, observed);
        check(empty != null, "0% remaining accepted");
        if (empty != null) {
            eq(empty.remaining(), "0%", "zero remaining");
            eq(empty.consumed(), "100%", "zero remaining means full usage");
        }
        WeeklyQuota full = WeeklyQuota.fromOfficialPage(100, observed + 1000L, observed);
        check(full != null, "100% remaining accepted");
        if (full != null) {
            eq(full.remaining(), "100%", "full remaining");
            eq(full.consumed(), "0%", "full remaining means no usage");
        }
        WeeklyQuota tiny = WeeklyQuota.fromOfficialPage(0.05, observed + 1000L, observed);
        check(tiny != null, "fractional remaining accepted");
        if (tiny != null) {
            eq(tiny.remaining(), "<0.1%", "tiny remaining never rounds to zero");
            eq(tiny.consumed(), ">99.9%", "tiny remaining means near-full usage");
        }

        for (double bad : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                -0.01, -1, 100.01, 101}) {
            check(WeeklyQuota.fromOfficialPage(bad, observed + 3600000L, observed) == null,
                    "reject page percent " + bad);
        }

        check(WeeklyQuota.fromOfficialPage(50, observed, observed) == null, "reject reset at observation time");
        check(WeeklyQuota.fromOfficialPage(50, observed - 1, observed) == null, "reject expired reset");
        check(WeeklyQuota.fromOfficialPage(50, observed - week, observed) == null, "reject long-expired reset");
        check(WeeklyQuota.fromOfficialPage(50, observed + week, observed) != null, "seven-day reset boundary accepted");
        check(WeeklyQuota.fromOfficialPage(50, observed + week + 1, observed) == null, "reset beyond seven days rejected");
        check(WeeklyQuota.fromOfficialPage(50, observed + 30 * 86400000L, observed) == null, "multi-week reset rejected");
        check(WeeklyQuota.fromOfficialPage(50, observed + 3600000L, 0) == null, "reject missing observation time");
        check(WeeklyQuota.fromOfficialPage(50, observed + 3600000L, -1) == null, "reject negative observation time");
        check(WeeklyQuota.fromOfficialPage(50, -1, observed) == null, "reject negative reset");
        check(WeeklyQuota.fromOfficialPage(50, 0, observed) == null, "reject unknown reset on page");
        check(WeeklyQuota.fromOfficialPage(50, observed + 3600000L, observed + 3600001L) == null,
                "reject observation after reset");
        long resetSeconds = (observed + 3600000L) / 1000L;
        long observedSeconds = observed / 1000L;
        check(WeeklyQuota.fromOfficialPage(50, resetSeconds, observed) == null,
                "reject epoch-seconds reset for page");
        check(WeeklyQuota.fromOfficialPage(50, resetSeconds, observedSeconds) == null,
                "reject epoch-seconds pair for page");
        check(WeeklyQuota.fromOfficialPage(50, (observed + 3600000L) * 1000L, observed) == null,
                "reject epoch-microseconds reset for page");
    }

    // ---------------------------------------------------------------------
    // 解析加固：嵌套 limitId、错误时间、模棱两可窗口
    // ---------------------------------------------------------------------
    private static void testQuotaValidation() throws Exception {
        long now = 1800000000000L;
        long week = 7L * 24 * 60 * 60 * 1000;
        long reset = now + 3600000L;

        eq(readEventSecondary(weeklyItem(25, reset), now).remaining(), "75%", "baseline event reading");

        // 嵌套 rateLimits.limitId：未知或非文本的标识不能落空通过
        JSONObject appLimit = new JSONObject().put("rateLimits", new JSONObject()
                .put("limitId", "third_party_app").put("secondary", weeklyItem(25, reset)));
        check(WeeklyQuota.fromEvent(appLimit, now) == null, "reject unknown nested rateLimits.limitId");
        JSONObject nestedSnake = new JSONObject().put("rate_limits", new JSONObject()
                .put("limit_id", "separate-app-limit").put("secondary", weeklyItem(25, reset)));
        check(WeeklyQuota.fromEvent(nestedSnake, now) == null, "reject unknown nested rate_limits.limit_id");
        JSONObject nestedNumber = new JSONObject().put("rateLimits", new JSONObject()
                .put("limitId", 7).put("secondary", weeklyItem(25, reset)));
        check(WeeklyQuota.fromEvent(nestedNumber, now) == null, "reject non-text nested limitId");
        JSONObject nestedCodex = new JSONObject().put("rateLimits", new JSONObject()
                .put("limitId", "codex").put("secondary", weeklyItem(25, reset)));
        eq(WeeklyQuota.fromEvent(nestedCodex, now).remaining(), "75%", "accept known nested codex limitId");
        JSONObject nestedChatgpt = new JSONObject().put("rate_limits", new JSONObject()
                .put("limit_id", "ChatGPT").put("secondary", weeklyItem(25, reset)));
        eq(WeeklyQuota.fromEvent(nestedChatgpt, now).remaining(), "75%", "accept known nested chatgpt limit_id");
        JSONObject knownTopUnknownNested = new JSONObject().put("metered_limit_name", "codex")
                .put("rateLimits", new JSONObject().put("limitId", "some-app")
                        .put("secondary", weeklyItem(25, reset)));
        check(WeeklyQuota.fromEvent(knownTopUnknownNested, now) == null,
                "unknown nested limitId rejected even with known top-level meter");
        JSONObject nestedEmpty = new JSONObject().put("rateLimits", new JSONObject()
                .put("limitId", "").put("secondary", weeklyItem(25, reset)));
        eq(WeeklyQuota.fromEvent(nestedEmpty, now).remaining(), "75%", "empty nested limitId is unset");

        // 错误时间：显式给出却无法解析/为零/冲突的重置时间必须拒绝，不能当成“未知”
        check(readEventSecondary(new JSONObject().put("window_minutes", 10080)
                .put("used_percent", 25).put("resets_at", "2000-01-01T00:00:00Z"), now) == null,
                "reject text reset time");
        check(readEventSecondary(new JSONObject().put("window_minutes", 10080)
                .put("used_percent", 25).put("resets_at", 0), now) == null,
                "reject zero reset time");
        check(readEventSecondary(new JSONObject().put("window_minutes", 10080)
                .put("used_percent", 25).put("resets_at", -1), now) == null,
                "reject negative reset time");
        check(readEventSecondary(new JSONObject().put("window_minutes", 10080)
                .put("used_percent", 25).put("resets_at", 1800003600.5), now) == null,
                "reject fractional reset time");
        check(readEventSecondary(new JSONObject().put("window_minutes", 10080)
                .put("used_percent", 25).put("resets_at", true), now) == null,
                "reject boolean reset time");
        check(readEventSecondary(new JSONObject().put("window_minutes", 10080)
                .put("used_percent", 25).put("resets_at", now), now) == null,
                "reject reset at current time");
        check(readEventSecondary(new JSONObject().put("window_minutes", 10080)
                .put("used_percent", 25).put("resets_at", now - 1), now) == null,
                "reject reset in the past");
        check(readEventSecondary(new JSONObject().put("window_minutes", 10080)
                .put("used_percent", 25).put("resets_at", now + week + 300001L), now) == null,
                "reject reset beyond weekly range");
        JSONObject conflictingReset = new JSONObject().put("window_minutes", 10080)
                .put("used_percent", 25).put("reset_at", reset).put("resetsAt", reset + 60000L);
        check(readEventSecondary(conflictingReset, now) == null, "reject conflicting reset aliases");
        JSONObject agreeingReset = new JSONObject().put("window_minutes", 10080)
                .put("used_percent", 25).put("reset_at", reset / 1000L).put("resetsAt", reset);
        WeeklyQuota sameInstant = readEventSecondary(agreeingReset, now);
        check(sameInstant != null, "accept equivalent seconds and milliseconds reset aliases");
        if (sameInstant != null) eq(sameInstant.resetMs, reset, "seconds alias normalized to milliseconds");
        WeeklyQuota secondsOnly = readEventSecondary(new JSONObject().put("window_minutes", 10080)
                .put("used_percent", 25).put("resets_at", reset / 1000L), now);
        check(secondsOnly != null, "accept epoch-seconds reset for event");
        if (secondsOnly != null) eq(secondsOnly.resetMs, reset, "event seconds reset normalized");
        check(readEventSecondary(weeklyItem(25, reset), 0) == null, "reject zero current time");
        check(readEventSecondary(weeklyItem(25, reset), -now) == null, "reject negative current time");
        java.util.Map<String, String> timedHeaders = new java.util.HashMap<>();
        timedHeaders.put("x-codex-secondary-window-minutes", "10080");
        timedHeaders.put("x-codex-secondary-used-percent", "25");
        check(WeeklyQuota.fromHeaders(timedHeaders::get, 0) == null, "reject headers with zero current time");

        // 模棱两可窗口：别名互相矛盾，或同时出现两个不同的七天窗口，都不猜
        check(readEventSecondary(new JSONObject().put("window_minutes", 10080)
                .put("limit_window_seconds", 18000).put("used_percent", 25).put("resets_at", reset), now) == null,
                "reject contradicting window length aliases");
        check(readEventSecondary(new JSONObject().put("window_minutes", 10080)
                .put("window_duration_mins", 300).put("used_percent", 25).put("resets_at", reset), now) == null,
                "reject conflicting camel and snake window aliases");
        check(readEventSecondary(new JSONObject().put("window_minutes", 10080)
                .put("windowDurationMins", "seven days").put("used_percent", 25).put("resets_at", reset), now) == null,
                "reject malformed window alias");
        eq(readEventSecondary(new JSONObject().put("window_minutes", 10080)
                .put("limit_window_seconds", 604800).put("used_percent", 25).put("resets_at", reset), now).remaining(),
                "75%", "agreeing window length aliases accepted");
        eq(readEventSecondary(new JSONObject().put("limit_window_seconds", 604800)
                .put("used_percent", 25).put("resets_at", reset), now).remaining(),
                "75%", "seconds-only weekly window accepted");
        check(readEventSecondary(new JSONObject().put("window_minutes", 10080)
                .put("used_percent", 25).put("usedPercent", 40).put("resets_at", reset), now) == null,
                "reject conflicting percent aliases");
        eq(readEventSecondary(new JSONObject().put("window_minutes", 10080)
                .put("used_percent", 25).put("usedPercent", 25).put("resets_at", reset), now).remaining(),
                "75%", "agreeing percent aliases accepted");

        JSONObject primaryWeekly = weeklyItem(10, reset);
        JSONObject secondaryWeekly = weeklyItem(20, reset);
        JSONObject fiveHour = new JSONObject().put("window_minutes", 300).put("used_percent", 90)
                .put("resets_at", reset);
        check(readEventSecondary(new JSONObject().put("window_minutes", 300).put("used_percent", 90)
                .put("resets_at", reset), now) == null, "reject five-hour event");
        check(readEventSecondary(new JSONObject().put("limit_window_seconds", 18000).put("used_percent", 90)
                .put("resets_at", reset), now) == null, "reject five-hour seconds-only event");
        check(WeeklyQuota.fromEvent(new JSONObject().put("rate_limits", new JSONObject()
                .put("primary", primaryWeekly).put("secondary", secondaryWeekly)), now) == null,
                "reject two different weekly windows");
        eq(WeeklyQuota.fromEvent(new JSONObject().put("rate_limits", new JSONObject()
                .put("primary", primaryWeekly).put("secondary", weeklyItem(10, reset))), now).remaining(),
                "90%", "identical weekly windows are not ambiguous");
        eq(WeeklyQuota.fromEvent(new JSONObject().put("rate_limits", new JSONObject()
                .put("primary", fiveHour).put("secondary", secondaryWeekly)), now).remaining(),
                "80%", "five-hour window ignored next to weekly window");
        eq(WeeklyQuota.fromEvent(new JSONObject().put("rate_limits", new JSONObject()
                .put("primary", primaryWeekly).put("secondary", fiveHour)), now).remaining(),
                "90%", "weekly primary kept when secondary is five hours");
        eq(WeeklyQuota.fromEvent(new JSONObject().put("rate_limits", new JSONObject()
                .put("primary", primaryWeekly).put("secondary", new JSONObject()
                        .put("window_minutes", 10080).put("used_percent", 20)
                        .put("resets_at", "bad"))), now).remaining(),
                "90%", "malformed secondary ignored when primary is clearly weekly");
        check(WeeklyQuota.fromEvent(new JSONObject()
                .put("rate_limits", new JSONObject().put("secondary", primaryWeekly))
                .put("rateLimits", new JSONObject().put("secondary", secondaryWeekly)), now) == null,
                "reject conflicting weekly windows across containers");

        // Header 解析同样拒绝冲突窗口与错误时间
        java.util.Map<String, String> headers = new java.util.HashMap<>();
        headers.put("x-codex-secondary-window-minutes", "10080");
        headers.put("x-codex-secondary-used-percent", "25");
        headers.put("x-codex-secondary-reset-at", "1800003600");
        WeeklyQuota header = WeeklyQuota.fromHeaders(headers::get, now);
        check(header != null, "baseline header reading");
        if (header != null) eq(header.resetMs, reset, "header seconds reset normalized to milliseconds");
        headers.put("x-codex-primary-window-minutes", "10080");
        headers.put("x-codex-primary-used-percent", "40");
        headers.put("x-codex-primary-reset-at", "1800003600");
        check(WeeklyQuota.fromHeaders(headers::get, now) == null, "reject conflicting weekly headers");
        headers.put("x-codex-primary-used-percent", "25");
        eq(WeeklyQuota.fromHeaders(headers::get, now).remaining(), "75%", "identical weekly headers accepted");
        headers.put("x-chatgpt-secondary-window-minutes", "10080");
        headers.put("x-chatgpt-secondary-used-percent", "60");
        headers.put("x-chatgpt-secondary-reset-at", "1800003600");
        check(WeeklyQuota.fromHeaders(headers::get, now) == null, "reject conflicting weekly header families");
        headers.put("x-chatgpt-secondary-used-percent", "25");
        eq(WeeklyQuota.fromHeaders(headers::get, now).remaining(), "75%", "identical weekly header families accepted");
        headers.put("x-codex-secondary-reset-at", "1800007200");
        check(WeeklyQuota.fromHeaders(headers::get, now) == null, "reject conflicting weekly header reset times");

        java.util.Map<String, String> zeroResetHeaders = new java.util.HashMap<>();
        zeroResetHeaders.put("x-codex-secondary-window-minutes", "10080");
        zeroResetHeaders.put("x-codex-secondary-used-percent", "25");
        zeroResetHeaders.put("x-codex-secondary-reset-at", "0");
        check(WeeklyQuota.fromHeaders(zeroResetHeaders::get, now) == null, "reject zero header reset time");
        zeroResetHeaders.remove("x-codex-secondary-reset-at");
        WeeklyQuota unknownResetHeader = WeeklyQuota.fromHeaders(zeroResetHeaders::get, now);
        check(unknownResetHeader != null, "missing header reset stays unknown");
        if (unknownResetHeader != null) eq(unknownResetHeader.resetMs, 0L, "missing header reset is zero");
    }

    private static void testPhotos() throws Exception {
        Models.ModelInfo model = new Models.ModelInfo("vision", "vision", Arrays.asList("low","high"), "low");
        Models.Message question = new Models.Message("user", "", "done", 1);
        question.photos.add(java.util.UUID.randomUUID().toString()+".jpg");
        Models.Conversation c = new Models.Conversation(); c.id="chat"; c.messages.add(question);
        String stored=ChatStore.serialize(Collections.singletonList(c));
        check(!stored.contains("base64"),"no base64 in history");
        List<Models.Message> roundTrip=ChatStore.parse(stored).get(0).messages;
        eq(roundTrip.get(0).photos, question.photos,"preserve image reference");
        JSONObject body = ApiClient.buildResponsesBody(model,"",roundTrip, f -> "data:image/jpeg;base64,TEST");
        JSONArray content=body.getJSONArray("input").getJSONObject(0).getJSONArray("content");
        eq(content.length(),1,"image-only message");
        eq(content.getJSONObject(0).getString("type"),"input_image","image data part");
        check(!body.has("reasoning") && !body.has("tools"),"no extra options");
        question.content="说明图片";
        body=ApiClient.buildResponsesBody(model,"high",c.messages,f -> "data:image/jpeg;base64,TEST");
        content=body.getJSONArray("input").getJSONObject(0).getJSONArray("content");
        eq(content.getJSONObject(0).getString("text"),question.content,"preserve text");
        eq(content.getJSONObject(1).getString("type"),"input_image","mixed message");
        eq(body.getJSONObject("reasoning").getString("effort"),"high","reasoning + picture");
    }

    private static void run(String name, TestBody body) {
        int passBefore = passed;
        int failBefore = failed;
        try {
            body.run();
        } catch (Throwable t) {
            failed++;
            failures.add(name + ": unexpected " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        if (failed == failBefore) {
            System.out.println("PASS " + name + " (" + (passed - passBefore) + " checks)");
        } else {
            System.out.println("FAIL " + name + " (" + (failed - failBefore) + " failed)");
        }
    }

    private static void check(boolean condition, String message) {
        if (condition) {
            passed++;
        } else {
            failed++;
            failures.add(message);
        }
    }

    private static void eq(Object actual, Object expected, String message) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        check(ok, message + " expected=<" + expected + "> actual=<" + actual + ">");
    }

    private static void listEq(List<String> actual, List<String> expected, String message) {
        eq(actual, expected, message);
    }

    private static Models.ModelInfo modelFromLevels(String slug, String levelsJson) throws JSONException {
        JSONObject api = new JSONObject("{\"supported_reasoning_levels\":" + levelsJson + "}");
        return new Models.ModelInfo(slug, "Display " + slug, ApiClient.reasoningLevels(api));
    }

    private static Models.Message msg(String role, String content) {
        return new Models.Message(role, content, Models.STATUS_DONE, 0);
    }

    private static Set<String> keysOf(JSONObject obj) {
        Set<String> keys = new HashSet<>();
        Iterator<String> it = obj.keys();
        while (it.hasNext()) {
            keys.add(it.next());
        }
        return keys;
    }

    private static Set<String> setOf(String... values) {
        return new HashSet<>(Arrays.asList(values));
    }

    private static final String[] FORBIDDEN_TOP_LEVEL = {
            "tools", "tool_choice", "parallel_tool_calls", "web_search", "web_search_preview",
            "search", "include", "reasoning_effort", "temperature", "max_output_tokens"
    };

    private static void assertBodyKeys(JSONObject body, boolean expectReasoning, String ctx) {
        Set<String> expected = setOf("model", "input", "store", "stream");
        if (expectReasoning) {
            expected.add("reasoning");
        }
        eq(keysOf(body), expected, ctx + " top-level keys");
        for (String forbidden : FORBIDDEN_TOP_LEVEL) {
            check(!body.has(forbidden), ctx + " must not contain top-level field " + forbidden);
        }
    }

    private static void assertReasoningEffort(JSONObject body, String expectedEffort, String ctx) {
        check(body.has("reasoning"), ctx + " should contain reasoning");
        JSONObject reasoning = body.optJSONObject("reasoning");
        check(reasoning != null, ctx + " reasoning should be a JSON object");
        if (reasoning != null) {
            eq(keysOf(reasoning), setOf("effort"), ctx + " reasoning keys");
            eq(reasoning.optString("effort", null), expectedEffort, ctx + " reasoning.effort");
        }
    }

    private static void assertNoReasoning(JSONObject body, String ctx) {
        check(!body.has("reasoning"), ctx + " should omit reasoning (follow model default)");
    }

    private static void assertInputItems(List<Models.Message> expected, JSONObject body, String ctx) {
        JSONArray input = body.optJSONArray("input");
        check(input != null, ctx + " input should be an array");
        if (input == null) {
            return;
        }
        eq(input.length(), expected.size(), ctx + " input length");
        int n = Math.min(input.length(), expected.size());
        for (int i = 0; i < n; i++) {
            JSONObject item = input.optJSONObject(i);
            check(item != null, ctx + " input[" + i + "] should be an object");
            if (item == null) {
                continue;
            }
            eq(keysOf(item), setOf("role", "content"), ctx + " input[" + i + "] keys");
            eq(item.optString("role", null), expected.get(i).role, ctx + " input[" + i + "].role");
            eq(item.optString("content", null), expected.get(i).content, ctx + " input[" + i + "].content");
        }
    }

    // ---------------------------------------------------------------------
    // 1. reasoningLevels 解析
    // ---------------------------------------------------------------------
    private static void testReasoningLevelsParsing() throws Exception {
        JSONObject model = new JSONObject("{\"supported_reasoning_levels\":["
                + "\"none\",\" low \",\"medium\",\"low\",\"\",\"   \",null,42,true,"
                + "{\"effort\":\"xhigh\"},{\"effort\":\" high \"},{\"effort\":7},{\"foo\":\"bar\"}"
                + "]}");
        listEq(ApiClient.reasoningLevels(model),
                Arrays.asList("none", "low", "medium", "xhigh", "high"),
                "string/object levels are trimmed, invalid skipped, duplicates removed in first-seen order");

        JSONObject allDuplicates = new JSONObject("{\"supported_reasoning_levels\":[\"high\",\"high\",\" high \",{\"effort\":\"high\"}]}");
        listEq(ApiClient.reasoningLevels(allDuplicates),
                Collections.singletonList("high"),
                "all duplicate forms collapse to one entry");

        JSONObject onlyObjects = new JSONObject("{\"supported_reasoning_levels\":[{\"effort\":\"none\"},{\"effort\":\"minimal\"}]}");
        listEq(ApiClient.reasoningLevels(onlyObjects),
                Arrays.asList("none", "minimal"),
                "object entries use effort field");

        JSONObject noneValid = new JSONObject("{\"supported_reasoning_levels\":[\"\",null,{},[],{\"effort\":false}]}");
        listEq(ApiClient.reasoningLevels(noneValid),
                Collections.<String>emptyList(),
                "invalid entries only yields empty list");
    }

    // ---------------------------------------------------------------------
    // 2. reasoningLevels 回退字段与优先级
    // ---------------------------------------------------------------------
    private static void testReasoningLevelsFallback() throws Exception {
        JSONObject fallbackOnly = new JSONObject("{\"supported_reasoning_efforts\":[\"low\",{\"effort\":\"high\"},\" low \",\"high\"]}");
        listEq(ApiClient.reasoningLevels(fallbackOnly),
                Arrays.asList("low", "high"),
                "falls back to supported_reasoning_efforts with same parsing/dedupe");

        JSONObject bothPresent = new JSONObject("{\"supported_reasoning_levels\":[\"medium\",\"high\"],"
                + "\"supported_reasoning_efforts\":[\"low\"]}");
        listEq(ApiClient.reasoningLevels(bothPresent),
                Arrays.asList("medium", "high"),
                "supported_reasoning_levels wins when both arrays exist");

        JSONObject emptyLevels = new JSONObject("{\"supported_reasoning_levels\":[],"
                + "\"supported_reasoning_efforts\":[\"low\"]}");
        listEq(ApiClient.reasoningLevels(emptyLevels),
                Collections.<String>emptyList(),
                "present-but-empty supported_reasoning_levels does not fall back");

        JSONObject invalidLevels = new JSONObject("{\"supported_reasoning_levels\":[\"\",null,{\"foo\":1}],"
                + "\"supported_reasoning_efforts\":[\"low\"]}");
        listEq(ApiClient.reasoningLevels(invalidLevels),
                Collections.<String>emptyList(),
                "present supported_reasoning_levels with only invalid entries does not fall back");

        JSONObject wrongType = new JSONObject("{\"supported_reasoning_levels\":\"low\","
                + "\"supported_reasoning_efforts\":[\"low\",\"high\"]}");
        listEq(ApiClient.reasoningLevels(wrongType),
                Arrays.asList("low", "high"),
                "non-array supported_reasoning_levels falls back to efforts");

        JSONObject missing = new JSONObject("{\"slug\":\"gpt-plain\",\"display_name\":\"Plain\"}");
        listEq(ApiClient.reasoningLevels(missing),
                Collections.<String>emptyList(),
                "missing both fields yields empty list");
    }

    // ---------------------------------------------------------------------
    // 3. resolveEffort
    // ---------------------------------------------------------------------
    private static void testResolveEffort() {
        List<String> allLevels = Arrays.asList("none", "minimal", "low", "medium", "high", "xhigh");
        Models.ModelInfo full = new Models.ModelInfo("m-full", "Full", allLevels);

        eq(full.resolveEffort("none"), "none", "explicit none is a real selection");
        for (String level : allLevels) {
            eq(full.resolveEffort(level), level, "supported level resolves to itself: " + level);
        }
        eq(full.resolveEffort(""), "", "empty choice resolves to empty (server default)");
        eq(full.resolveEffort(null), "", "null choice resolves to empty");
        eq(full.resolveEffort("auto"), "", "unknown choice resolves to empty");
        eq(full.resolveEffort("ultra"), "", "out-of-range choice resolves to empty");
        eq(full.resolveEffort("LOW"), "", "choice is case-sensitive");
        eq(full.resolveEffort(" low "), "", "choice is not trimmed");
        eq(full.resolveEffort("none "), "", "none with trailing space is not accepted");

        Models.ModelInfo withoutNone = new Models.ModelInfo("m-no-none", "No None",
                Arrays.asList("low", "medium", "high"));
        eq(withoutNone.resolveEffort("none"), "", "explicit none rejected when model lacks none");
        eq(withoutNone.resolveEffort("low"), "low", "low supported without none");
        eq(withoutNone.resolveEffort("xhigh"), "", "xhigh unsupported for model");

        Models.ModelInfo onlyNone = new Models.ModelInfo("m-only-none", "Only None",
                Collections.singletonList("none"));
        eq(onlyNone.resolveEffort("none"), "none", "none-only model accepts none");
        eq(onlyNone.resolveEffort("low"), "", "none-only model rejects low");
        eq(onlyNone.resolveEffort(""), "", "none-only model empty choice");

        Models.ModelInfo noneSupported = new Models.ModelInfo("m-empty", "Empty",
                Collections.<String>emptyList());
        eq(noneSupported.resolveEffort("none"), "", "empty-support model rejects none");
        eq(noneSupported.resolveEffort(""), "", "empty-support model empty choice");
        eq(noneSupported.resolveEffort(null), "", "empty-support model null choice");
    }

    // ---------------------------------------------------------------------
    // 4. 空/失效档位跟随模型默认
    // ---------------------------------------------------------------------
    private static void testEmptyOrInvalidChoiceFollowsModel() throws Exception {
        Models.ModelInfo withNone = modelFromLevels("gpt-with-none", "[\"none\",\"low\",\"medium\",\"high\"]");
        Models.ModelInfo withoutNone = modelFromLevels("gpt-without-none", "[\"low\",\"medium\",\"high\"]");
        Models.ModelInfo emptyLevels = modelFromLevels("gpt-empty", "[]");
        Models.ModelInfo onlyLow = modelFromLevels("gpt-only-low", "[\"low\"]");

        List<Models.Message> history = Arrays.asList(msg("user", "hi"), msg("assistant", "hello"));

        List<String> invalidChoices = new ArrayList<>();
        invalidChoices.add("");
        invalidChoices.add(null);
        invalidChoices.add("auto");
        invalidChoices.add("ultra");
        invalidChoices.add("LOW");
        invalidChoices.add(" none ");
        invalidChoices.add("unknown");

        Models.ModelInfo[] models = {withNone, withoutNone, emptyLevels, onlyLow};
        for (Models.ModelInfo model : models) {
            for (String choice : invalidChoices) {
                String ctx = "model=" + model.slug + " choice=" + String.valueOf(choice);
                JSONObject body = ApiClient.buildResponsesBody(model, choice, history);
                assertNoReasoning(body, ctx);
                assertBodyKeys(body, false, ctx);
                eq(body.getString("model"), model.slug, ctx + " model slug");
                assertInputItems(history, body, ctx);
            }
        }

        // 明确不在支持范围内的档位也必须省略 reasoning，而不是硬编码默认值。
        JSONObject body = ApiClient.buildResponsesBody(withoutNone, "none", history);
        assertNoReasoning(body, "model without none + explicit none");
        assertBodyKeys(body, false, "model without none + explicit none");

        JSONObject emptyBody = ApiClient.buildResponsesBody(onlyLow, "high", history);
        assertNoReasoning(emptyBody, "model only-low + high");
    }

    // ---------------------------------------------------------------------
    // 5. 显式 none 和各档位
    // ---------------------------------------------------------------------
    private static void testExplicitNoneAndAllLevels() throws Exception {
        JSONObject api = new JSONObject("{\"supported_reasoning_levels\":["
                + "\"none\",{\"effort\":\"low\"},\"medium\",\" high \",\"high\",{\"effort\":\"xhigh\"}]}");
        Models.ModelInfo model = new Models.ModelInfo("gpt-reason", "Reason",
                ApiClient.reasoningLevels(api));
        listEq(model.efforts, Arrays.asList("none", "low", "medium", "high", "xhigh"),
                "deduped levels preserve order for body test");

        List<Models.Message> history = Arrays.asList(msg("user", "问题"), msg("assistant", "回答"));

        for (String level : model.efforts) {
            String ctx = "choice=" + level;
            JSONObject body = ApiClient.buildResponsesBody(model, level, history);
            assertBodyKeys(body, true, ctx);
            assertReasoningEffort(body, level, ctx);
            assertInputItems(history, body, ctx);
        }

        // 显式 none 不能和空选择混淆：必须真的发出 reasoning.effort=none。
        JSONObject noneBody = ApiClient.buildResponsesBody(model, "none", history);
        assertBodyKeys(noneBody, true, "explicit none");
        assertReasoningEffort(noneBody, "none", "explicit none");
        eq(noneBody.getJSONObject("reasoning").getString("effort"), "none",
                "explicit none serialized as none, not omitted");

        // 不支持 none 的模型，即使调用方显式传 none 也跟随模型默认（省略 reasoning）。
        Models.ModelInfo noNone = modelFromLevels("gpt-no-none", "[\"low\",\"medium\",\"high\"]");
        JSONObject rejected = ApiClient.buildResponsesBody(noNone, "none", history);
        assertNoReasoning(rejected, "unsupported explicit none");
        assertBodyKeys(rejected, false, "unsupported explicit none");
    }

    // ---------------------------------------------------------------------
    // 6. 无搜索工具与禁止字段
    // ---------------------------------------------------------------------
    private static void testNoSearchToolsOrForbiddenFields() throws Exception {
        Models.ModelInfo model = modelFromLevels("gpt-5", "[\"none\",\"low\",\"medium\",\"high\"]");
        List<Models.Message> history = Arrays.asList(msg("user", "plain question"), msg("assistant", "plain answer"));

        for (String choice : new String[]{"", "none", "medium"}) {
            JSONObject body = ApiClient.buildResponsesBody(model, choice, history);
            String ctx = "choice=" + choice;
            assertBodyKeys(body, !choice.isEmpty(), ctx);
            for (String forbidden : FORBIDDEN_TOP_LEVEL) {
                check(!body.toString().contains("\"" + forbidden + "\""),
                        ctx + " serialized body must not mention key " + forbidden);
            }
            JSONArray input = body.getJSONArray("input");
            for (int i = 0; i < input.length(); i++) {
                JSONObject item = input.getJSONObject(i);
                eq(keysOf(item), setOf("role", "content"), ctx + " input[" + i + "] has only role/content");
                String role = item.getString("role");
                check(Models.ROLE_USER.equals(role) || Models.ROLE_ASSISTANT.equals(role),
                        ctx + " input[" + i + "] role must be user/assistant, got " + role);
                check(!item.has("type"), ctx + " input[" + i + "] must not be a tool item");
                check(!item.has("call_id"), ctx + " input[" + i + "] must not carry call_id");
            }
            if (body.has("reasoning")) {
                eq(keysOf(body.getJSONObject("reasoning")), setOf("effort"),
                        ctx + " reasoning has only effort");
            }
        }
    }

    // ---------------------------------------------------------------------
    // 7. 保留原消息
    // ---------------------------------------------------------------------
    private static void testPreservesMessagesAndOrder() throws Exception {
        Models.ModelInfo model = modelFromLevels("gpt-5", "[\"low\",\"medium\",\"high\"]");

        List<Models.Message> history = new ArrayList<>();
        Models.Message user1 = msg(Models.ROLE_USER, "你好\n世界");
        Models.Message assistant1 = msg(Models.ROLE_ASSISTANT, "第一行\n\n第二行");
        Models.Message stoppedAssistant = msg(Models.ROLE_ASSISTANT, "被停止但保留的原文");
        stoppedAssistant.status = Models.STATUS_STOPPED;
        Models.Message nullContent = new Models.Message();
        nullContent.role = Models.ROLE_USER;
        nullContent.content = null;
        Models.Message emptyContent = msg(Models.ROLE_USER, "");
        Models.Message system = msg("system", "system prompt");
        Models.Message tool = msg("tool", "tool output");
        Models.Message developer = msg("developer", "dev note");
        Models.Message user2 = msg(Models.ROLE_USER, "第三条 😀 \"quoted\" {json} \\ slash");
        Models.Message assistant2 = msg(Models.ROLE_ASSISTANT, "回复");

        history.add(user1);
        history.add(null);
        history.add(assistant1);
        history.add(stoppedAssistant);
        history.add(nullContent);
        history.add(emptyContent);
        history.add(system);
        history.add(tool);
        history.add(developer);
        history.add(user2);
        history.add(assistant2);

        int originalSize = history.size();
        JSONObject body = ApiClient.buildResponsesBody(model, "medium", history);
        assertBodyKeys(body, true, "preserve history");
        assertReasoningEffort(body, "medium", "preserve history");

        List<Models.Message> expected = Arrays.asList(
                user1, assistant1, stoppedAssistant, user2, assistant2);
        assertInputItems(expected, body, "preserve history");

        JSONArray input = body.getJSONArray("input");
        eq(input.length(), 5, "skips null/empty/system/tool/developer messages");
        eq(input.getJSONObject(0).getString("content"), "你好\n世界", "first user message exact");
        eq(input.getJSONObject(1).getString("content"), "第一行\n\n第二行", "assistant multiline exact");
        eq(input.getJSONObject(2).getString("content"), "被停止但保留的原文", "stopped assistant content kept");
        eq(input.getJSONObject(3).getString("content"), "第三条 😀 \"quoted\" {json} \\ slash",
                "unicode/quotes/slash content exact");
        eq(input.getJSONObject(4).getString("content"), "回复", "final assistant content exact");

        eq(history.size(), originalSize, "history list not mutated in size");
        eq(history.get(0), user1, "history first element identity unchanged");
        eq(history.get(2), assistant1, "history third element identity unchanged");
        eq(user1.content, "你好\n世界", "original user message content unchanged");
        eq(assistant1.content, "第一行\n\n第二行", "original assistant message content unchanged");

        // null / empty history -> empty input array, still valid body.
        JSONObject nullHistory = ApiClient.buildResponsesBody(model, "", null);
        assertBodyKeys(nullHistory, false, "null history");
        eq(nullHistory.getJSONArray("input").length(), 0, "null history yields empty input");
        JSONObject emptyHistory = ApiClient.buildResponsesBody(model, "low", Collections.<Models.Message>emptyList());
        assertBodyKeys(emptyHistory, true, "empty history");
        eq(emptyHistory.getJSONArray("input").length(), 0, "empty history yields empty input");
        assertReasoningEffort(emptyHistory, "low", "empty history keeps reasoning");
    }

    // ---------------------------------------------------------------------
    // 8. 不同模型支持范围
    // ---------------------------------------------------------------------
    private static void testDifferentModelSupportRanges() throws Exception {
        Models.ModelInfo modelA = modelFromLevels("gpt-a", "[\"none\",\"low\",\"medium\",\"high\",\"xhigh\"]");
        Models.ModelInfo modelB = modelFromLevels("gpt-b", "[\"low\",\"medium\",\"high\"]");
        Models.ModelInfo modelC = modelFromLevels("gpt-c", "[\"minimal\",\"low\"]");
        Models.ModelInfo modelD = modelFromLevels("gpt-d", "[]");

        JSONObject effortsApi = new JSONObject("{\"supported_reasoning_efforts\":[\"low\",\"high\"]}");
        Models.ModelInfo modelE = new Models.ModelInfo("gpt-e", "E", ApiClient.reasoningLevels(effortsApi));

        listEq(modelA.efforts, Arrays.asList("none", "low", "medium", "high", "xhigh"), "model A levels");
        listEq(modelB.efforts, Arrays.asList("low", "medium", "high"), "model B levels");
        listEq(modelC.efforts, Arrays.asList("minimal", "low"), "model C levels");
        listEq(modelD.efforts, Collections.<String>emptyList(), "model D levels");
        listEq(modelE.efforts, Arrays.asList("low", "high"), "model E fallback levels");

        Models.ModelInfo[] models = {modelA, modelB, modelC, modelD, modelE};
        String[] choices = {"none", "minimal", "low", "medium", "high", "xhigh", "ultra", ""};
        List<Models.Message> history = Collections.singletonList(msg("user", "range check"));

        for (Models.ModelInfo model : models) {
            for (String choice : choices) {
                String ctx = "model=" + model.slug + " choice=" + choice;
                JSONObject body = ApiClient.buildResponsesBody(model, choice, history);
                boolean supported = model.efforts.contains(choice);
                eq(body.getString("model"), model.slug, ctx + " slug");
                if (supported) {
                    assertBodyKeys(body, true, ctx);
                    assertReasoningEffort(body, choice, ctx);
                } else {
                    assertNoReasoning(body, ctx);
                    assertBodyKeys(body, false, ctx);
                }
                assertInputItems(history, body, ctx);
            }
        }

        // 同一选择在不同模型上结果不同：none 只在 A 生效，xhigh 只在 A 生效，minimal 只在 C 生效。
        check(ApiClient.buildResponsesBody(modelA, "none", history).has("reasoning"),
                "none supported on model A");
        check(!ApiClient.buildResponsesBody(modelB, "none", history).has("reasoning"),
                "none unsupported on model B");
        check(!ApiClient.buildResponsesBody(modelC, "none", history).has("reasoning"),
                "none unsupported on model C");
        check(!ApiClient.buildResponsesBody(modelE, "none", history).has("reasoning"),
                "none unsupported on model E");
        check(ApiClient.buildResponsesBody(modelA, "xhigh", history).has("reasoning"),
                "xhigh supported on model A");
        check(!ApiClient.buildResponsesBody(modelB, "xhigh", history).has("reasoning"),
                "xhigh unsupported on model B");
        check(ApiClient.buildResponsesBody(modelC, "minimal", history).has("reasoning"),
                "minimal supported on model C");
        check(!ApiClient.buildResponsesBody(modelA, "minimal", history).has("reasoning"),
                "minimal unsupported on model A");
        check(ApiClient.buildResponsesBody(modelE, "high", history).has("reasoning"),
                "high supported on fallback model E");
        check(!ApiClient.buildResponsesBody(modelC, "high", history).has("reasoning"),
                "high unsupported on model C");
    }

    // ---------------------------------------------------------------------
    // 9. 请求体结构、类型、slug 与可重复性
    // ---------------------------------------------------------------------
    private static void testBodyStructureAndDeterminism() throws Exception {
        Models.ModelInfo model = new Models.ModelInfo("gpt-slug-only", "Pretty Display Name",
                Arrays.asList("none", "low", "medium"));
        List<Models.Message> history = Arrays.asList(msg("user", "hello"), msg("assistant", "world"));

        JSONObject body = ApiClient.buildResponsesBody(model, "low", history);
        assertBodyKeys(body, true, "structure");
        eq(body.getString("model"), "gpt-slug-only", "body uses slug, not display name");
        check(body.get("store") instanceof Boolean && Boolean.FALSE.equals(body.get("store")),
                "store is boolean false");
        check(body.get("stream") instanceof Boolean && Boolean.TRUE.equals(body.get("stream")),
                "stream is boolean true");
        check(body.get("input") instanceof JSONArray, "input is JSONArray");
        assertReasoningEffort(body, "low", "structure");

        // 序列化再解析仍保持相同语义。
        JSONObject roundTrip = new JSONObject(body.toString());
        eq(roundTrip.getString("model"), "gpt-slug-only", "round-trip model");
        check(Boolean.FALSE.equals(roundTrip.get("store")), "round-trip store false");
        check(Boolean.TRUE.equals(roundTrip.get("stream")), "round-trip stream true");
        eq(roundTrip.getJSONObject("reasoning").getString("effort"), "low", "round-trip effort");
        assertInputItems(history, roundTrip, "round-trip");

        // 重复调用结果稳定，不依赖共享可变状态。
        JSONObject bodyAgain = ApiClient.buildResponsesBody(model, "low", history);
        eq(bodyAgain.toString(), body.toString(), "repeated buildResponsesBody produces identical JSON");

        JSONObject api = new JSONObject("{\"supported_reasoning_levels\":[\"none\",\"low\",\"low\",{\"effort\":\"medium\"}]}");
        List<String> first = ApiClient.reasoningLevels(api);
        List<String> second = ApiClient.reasoningLevels(api);
        listEq(second, first, "repeated reasoningLevels calls identical");
        eq(first, Arrays.asList("none", "low", "medium"), "deduped levels stable");

        // 同一消息历史连续构造多个档位请求时，原消息内容不被改动。
        JSONObject noneBody = ApiClient.buildResponsesBody(model, "none", history);
        assertReasoningEffort(noneBody, "none", "repeated construction none");
        assertInputItems(history, noneBody, "repeated construction none");
        eq(history.get(0).content, "hello", "history content untouched after multiple builds");
        eq(history.get(1).content, "world", "history assistant content untouched after multiple builds");
    }
}
