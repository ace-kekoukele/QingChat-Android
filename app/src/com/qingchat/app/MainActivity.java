package com.qingchat.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * GPT 主界面：浅色简洁聊天 UI + 历史抽屉 + 模型选择 + 流式回复/停止。
 * 仅使用官方 Sign in with ChatGPT（loopback PKCE）与 ChatGPT 会员额度，不提供 API Key 入口。
 */
public class MainActivity extends Activity {

    private static final String PREFS = "qingchat_prefs";

    private AuthManager auth;
    private ApiClient api;
    private ChatCoordinator coordinator;
    private ChatStore chatStore;
    private SharedPreferences prefs;
    private Handler mainHandler;
    private ExecutorService networkExecutor;
    private ExecutorService chatExecutor;
    private ExecutorService diskExecutor;

    private final List<Models.Conversation> conversations = new ArrayList<>();
    private Models.Conversation currentConversation;
    private final List<Models.ModelInfo> models = new ArrayList<>();
    private Models.ModelInfo selectedModel;
    private boolean loadingModels;
    private int modelLoadSeq;
    private String modelsAccountKey = "";
    private boolean usagePaused;
    private boolean chatVisible;
    private boolean drawerOpen;
    private boolean signingIn;
    private long authGeneration;
    private volatile AuthManager.AuthAttempt currentAttempt;
    private LoginWindow loginWindow;
    private OfficialUsageWindow usageWindow;
    private Runnable afterStopAction;
    private boolean loadWarningShown;

    private Models.Conversation activeStreamConversation;
    private Models.Message activeAssistantMessage;
    private TextView activeAssistantText;
    private long lastStreamSaveMs;
    private ComposerDrafts drafts;
    private AttachmentPanel attachmentPanel;
    private PhotoStrip photoStrip;
    private ImageButton addFile;
    private AccountPortrait portrait;
    private String avatarTarget;
    private PlanMeter meter;
    private QuotaRing ring;
    private Models.Conversation displayedChat;
    private final StringBuilder replyBuffer = new StringBuilder();
    private boolean paintPending;
    private boolean codeGesture;
    private final Runnable paintReply = this::paintStream;

    private FrameLayoutRefs r;
    private int drawerWidth;

    private static final class FrameLayoutRefs {
        FrameLayout root;
        LinearLayout mainRoot;
        ImageButton menuBtn;
        ImageButton voiceCall, audio;
        EditText search;
        TextView modelChip, effortChip;
        ImageButton newChatTopBtn;
        FrameLayout contentArea;
        ChatScrollView chatScroll;
        LinearLayout chatContainer;
        LinearLayout emptyState;
        ScrollView authScroll;
        LinearLayout authContainer;
        LinearLayout composerArea;
        LinearLayout usageBanner;
        EditText input;
        ImageButton sendBtn;
        View scrim;
        LinearLayout drawer;
        LinearLayout historyContainer;
        TextView drawerAccountLabel;
        TextView drawerAccountPlan;
        FrameLayout progressOverlay;
        TextView progressText;
        TextView progressCancel;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        auth = new AuthManager(this, Endpoints.PRODUCTION);
        api = new ApiClient(Endpoints.PRODUCTION,
                file -> PhotoParts.dataUrl(getApplicationContext(), file),
                (key, quota, plan, credits) -> runOnUiThread(() -> {
                    if (!isDestroyed() && meter != null) meter.update(key, quota, plan, credits);
                }));
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        mainHandler = new Handler(Looper.getMainLooper());
        networkExecutor = Executors.newCachedThreadPool();
        chatExecutor = Executors.newCachedThreadPool();
        diskExecutor = Executors.newSingleThreadExecutor();
        coordinator = new ChatCoordinator(auth, api, chatExecutor, mainHandler);
        chatStore = new ChatStore(getFilesDir());
        conversations.addAll(chatStore.load());

        buildUi();
        drafts = new ComposerDrafts(r.input);
        setupWindowInsets();
        renderMainState();
        String warning = auth.getLoadWarning();
        if (warning != null && !warning.isEmpty() && !loadWarningShown) {
            loadWarningShown = true;
            showMessageDialog("登录凭据提示", warning);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (meter != null) meter.resume();
    }

    @Override
    protected void onPause() {
        if (usageWindow!=null && usageWindow.isQuick()) usageWindow.close();
        if (meter != null) meter.pause();
        if (drafts != null) drafts.flush();
        if (activeAssistantMessage != null) {
            activeAssistantMessage.content = replyBuffer.toString();
            saveChatsAsync();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (usageWindow != null) usageWindow.close();
        closeLoginWindow();
        if (attachmentPanel != null) attachmentPanel.dispose();
        if (meter != null) meter.detach();
        mainHandler.removeCallbacks(paintReply);
        coordinator.stop();
        modelLoadSeq++;
        signingIn = false;
        authGeneration++;
        auth.cancelCurrentAttempt();
        if (currentAttempt != null) {
            auth.cancelAttempt(currentAttempt);
            currentAttempt = null;
        }
        networkExecutor.shutdownNow();
        chatExecutor.shutdownNow();
        diskExecutor.shutdown();
    }

    @Override
    public void onBackPressed() {
        if (attachmentPanel.getVisibility() == View.VISIBLE) { closeAttachments(); return; }
        if (signingIn) {
            cancelSignIn();
            return;
        }
        if (drawerOpen) {
            closeDrawer();
            return;
        }
        super.onBackPressed();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        drawerWidth = computeDrawerWidth();
        ViewGroup.LayoutParams lp = r.drawer.getLayoutParams();
        lp.width = drawerWidth;
        r.drawer.setLayoutParams(lp);
        r.mainRoot.setTranslationX(drawerOpen?drawerWidth:0);
        r.drawer.setTranslationX(drawerOpen ? 0f : -drawerWidth);
        if (chatVisible) rebuildChat();
    }

    // ---------------------------------------------------------------------
    // Window / insets
    // ---------------------------------------------------------------------

    private void setupWindowInsets() {
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
            window.setStatusBarColor(Color.TRANSPARENT);
            window.setNavigationBarColor(Color.TRANSPARENT);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.setNavigationBarContrastEnforced(false);
                window.setStatusBarContrastEnforced(false);
            }
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.setSystemBarsAppearance(
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            }
            r.root.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        } else {
            window.setStatusBarColor(Ui.WHITE);
            window.setNavigationBarColor(Ui.WHITE);
            int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            window.getDecorView().setSystemUiVisibility(flags);
        }
    }

    // ---------------------------------------------------------------------
    // UI construction
    // ---------------------------------------------------------------------

    private int computeDrawerWidth() {
        int screen = getResources().getDisplayMetrics().widthPixels;
        return Math.round(screen * 0.80f);
    }

    private void buildUi() {
        r = new FrameLayoutRefs();
        drawerWidth = computeDrawerWidth();

        r.root = new FrameLayout(this);
        r.root.setBackgroundColor(Ui.BG);

        r.mainRoot = Ui.column(this);
        r.mainRoot.setBackgroundColor(Ui.BG);

        // Top bar
        LinearLayout topBar = Ui.row(this);
        topBar.setPadding(dp(2), 0, 0, 0);
        topBar.setBackgroundColor(Ui.BG);
        r.menuBtn = Ui.iconButton(this, R.drawable.ds_menu, Color.BLACK, "打开历史对话", 52);
        r.menuBtn.setOnClickListener(v -> openDrawer());
        topBar.addView(r.menuBtn);

        topBar.addView(new View(this), Ui.lp(0, dp(52), 1f));
        r.voiceCall=Ui.iconButton(this,R.drawable.ds_phone,Color.BLACK,"语音输入",56);
        r.voiceCall.setOnClickListener(v->voiceInput());
        topBar.addView(r.voiceCall);
        r.audio=Ui.iconButton(this,R.drawable.ds_mute,Color.BLACK,"声音设置",56);
        r.audio.setOnClickListener(v->startActivity(new Intent(android.provider.Settings.ACTION_SOUND_SETTINGS)));
        topBar.addView(r.audio);
        r.newChatTopBtn=Ui.iconButton(this,R.drawable.ds_new,Color.BLACK,"开启新对话",52);
        r.newChatTopBtn.setVisibility(View.GONE);
        r.newChatTopBtn.setOnClickListener(v -> {
            closeDrawer();
            stopThen(this::newChat);
        });
        for(ImageButton icon:new ImageButton[]{r.menuBtn,r.voiceCall,r.audio,r.newChatTopBtn}){int pad=dp(icon==r.menuBtn?15:icon==r.newChatTopBtn?14:17);icon.setPadding(pad,pad,pad,pad);}
        topBar.addView(r.newChatTopBtn);
        r.mainRoot.addView(topBar, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 54)));

        // Content area
        r.contentArea = new FrameLayout(this);
        r.contentArea.setBackgroundColor(Ui.BG);

        r.chatScroll = new ChatScrollView(this);
        r.chatScroll.setFillViewport(true);
        r.chatScroll.setVerticalScrollBarEnabled(false);
        r.chatScroll.setClipToPadding(false);
        r.chatContainer = Ui.column(this);
        r.chatContainer.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        r.chatScroll.addView(r.chatContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        r.contentArea.addView(r.chatScroll, Ui.match());
        r.chatScroll.attachButton(r.contentArea);

        r.emptyState = buildChatEmptyState();
        r.emptyState.setVisibility(View.GONE);
        r.contentArea.addView(r.emptyState, Ui.match());

        r.authScroll = new ScrollView(this);
        r.authScroll.setFillViewport(true);
        r.authScroll.setVerticalScrollBarEnabled(false);
        r.authContainer = Ui.column(this);
        r.authContainer.setGravity(Gravity.CENTER_HORIZONTAL);
        r.authContainer.setPadding(Ui.dp(this, 24), Ui.dp(this, 18), Ui.dp(this, 24), Ui.dp(this, 24));
        r.authScroll.addView(r.authContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        r.authScroll.setVisibility(View.GONE);
        r.contentArea.addView(r.authScroll, Ui.match());

        r.mainRoot.addView(r.contentArea, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Composer
        r.composerArea = Ui.column(this);
        r.composerArea.setBackgroundColor(Ui.BG);
        r.composerArea.setPadding(dp(13.5f),dp(9),dp(13.5f),dp(18));
        r.composerArea.setClipToPadding(false);
        r.mainRoot.setClipChildren(false);
        r.composerArea.setVisibility(View.GONE);

        r.usageBanner = buildUsageBanner();
        r.usageBanner.setVisibility(View.GONE);
        r.composerArea.addView(r.usageBanner, Ui.matchWidth());

        LinearLayout card=Ui.column(this);
        card.setBackground(Ui.roundRectStroke(this,Color.WHITE,29,0xffeeeeee,1));
        card.setElevation(dp(10));
        if(android.os.Build.VERSION.SDK_INT>=28)card.setOutlineSpotShadowColor(0x55222222);
        card.setPadding(dp(12),dp(1),dp(7),dp(5));
        LinearLayout inputBox=Ui.row(this);

        photoStrip = new PhotoStrip(this, diskExecutor, this::updateComposer);
        card.addView(photoStrip,Ui.matchWidth());
        r.input = new EditText(this);
        r.input.setBackground(null);
        r.input.setHintTextColor(0xffb6b8bb);
        r.input.setTextColor(Color.BLACK);
        r.input.setTextSize(TypedValue.COMPLEX_UNIT_DIP,23);
        r.input.setMinHeight(dp(59.5f));
        r.input.setMaxLines(5);
        r.input.setPadding(dp(6),dp(6),dp(6),dp(9));
        r.input.setGravity(Gravity.CENTER_VERTICAL);
        r.input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        r.input.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        r.input.setSelectAllOnFocus(false);
        r.input.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                updateComposer();
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        r.input.setOnLongClickListener(v->{if(r.input.length()>0)return false;voiceInput();return true;});
        card.addView(r.input,Ui.matchWidth());
        r.modelChip = modeButton("加载中…", R.drawable.ic_models, v -> showModelDialog());
        r.effortChip = modeButton("跟随模型", R.drawable.ds_atom, v -> showEffortDialog());
        inputBox.addView(r.modelChip, Ui.lp(0, dp(34), 1.4f));
        inputBox.addView(new View(this), Ui.lp(dp(9), 1));
        inputBox.addView(r.effortChip, Ui.lp(0, dp(34), 1f));
        inputBox.addView(new View(this),Ui.lp(dp(3),1));
        addFile = Ui.iconButton(this,R.drawable.ds_more,Color.BLACK,"添加附件",47);
        addFile.setPadding(dp(8),dp(8),dp(8),dp(8));
        addFile.setOnClickListener(v -> toggleAttachments());
        r.input.setOnClickListener(v -> closeAttachments());
        inputBox.addView(addFile);
        r.sendBtn=Ui.iconButton(this,R.drawable.ds_voice,Color.BLACK,"语音输入",47);
        r.sendBtn.setPadding(dp(8),dp(8),dp(8),dp(8));
        r.sendBtn.setOnClickListener(v -> {
            if (voiceMode()) { closeAttachments(); voiceInput(); return; }
            if (coordinator.isStreaming()) {
                coordinator.stop();
            } else {
                sendMessage();
            }
        });
        inputBox.addView(r.sendBtn);
        card.addView(inputBox,Ui.matchWidth());
        r.composerArea.addView(card,Ui.matchWidth());
        r.mainRoot.addView(r.composerArea, Ui.matchWidth());
        attachmentPanel = new AttachmentPanel(this, new AttachmentPanel.Listener() {
            @Override public void image(Uri uri) { closeAttachments(); photoStrip.accept(uri); }
            @Override public void text(Uri uri) { closeAttachments(); importText(uri); }
        });
        r.mainRoot.addView(attachmentPanel, Ui.matchWidth());

        r.root.addView(r.mainRoot, Ui.match());

        // Scrim
        r.scrim = new View(this);
        r.scrim.setBackgroundColor(Ui.SCRIM);
        r.scrim.setVisibility(View.GONE);
        r.scrim.setClickable(true);
        r.scrim.setOnClickListener(v -> closeDrawer());
        r.root.addView(r.scrim, Ui.match());

        // Drawer
        r.drawer = buildDrawer();
        FrameLayout.LayoutParams drawerLp = new FrameLayout.LayoutParams(drawerWidth,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START);
        r.drawer.setLayoutParams(drawerLp);
        r.drawer.setTranslationX(-drawerWidth);
        r.root.addView(r.drawer);

        // Progress overlay
        r.progressOverlay = buildProgressOverlay();
        r.root.addView(r.progressOverlay, Ui.match());

        setContentView(r.root);
    }

    private int dp(float value){return Ui.dp(this,value);}
    private TextView modeButton(String label, int icon, View.OnClickListener action) {
        TextView button = Ui.text(this, label, 14, 0xff4169ff, false);
        button.setGravity(Gravity.CENTER);
        button.setMaxLines(1);
        button.setEllipsize(android.text.TextUtils.TruncateAt.END);
        button.setCompoundDrawablesWithIntrinsicBounds(icon, 0, 0, 0);
        button.setCompoundDrawableTintList(ColorStateList.valueOf(0xff4169ff));
        button.setCompoundDrawablePadding(dp(4));
        button.setPadding(dp(7), 0, dp(7), 0);
        button.setAutoSizeTextTypeUniformWithConfiguration(10, 15, 1, TypedValue.COMPLEX_UNIT_DIP);
        button.setBackground(Ui.rippleRoundStroke(this, 0xffeef3ff, 18, 0xffcedfff, 1));
        button.setOnClickListener(action);
        return button;
    }

    private void voiceInput(){
        try{startActivityForResult(new Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,"free_form"),82);}
        catch(ActivityNotFoundException ex){r.input.requestFocus();getSystemService(android.view.inputmethod.InputMethodManager.class).showSoftInput(r.input,0);android.widget.Toast.makeText(this,"请用键盘上的语音输入",0).show();}
    }
    private boolean voiceMode() {
        return !coordinator.isStreaming() && !photoStrip.hasPhotos() && !photoStrip.busy()
                && r.input.getText().toString().trim().isEmpty();
    }

    private void toggleAttachments() {
        if (attachmentPanel.getVisibility() == View.VISIBLE) { closeAttachments(); return; }
        r.input.clearFocus();
        getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(r.input.getWindowToken(),0);
        attachmentPanel.open();
        addFile.animate().rotation(45).setDuration(150).start();
        addFile.setContentDescription("关闭附件");
    }

    private void closeAttachments() {
        attachmentPanel.close();
        addFile.animate().rotation(0).setDuration(150).start();
        addFile.setContentDescription("添加附件");
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        attachmentPanel.permissions(request);
    }

    private void editAvatar(String key) {
        new AlertDialog.Builder(this).setTitle("账号头像")
                .setItems(new String[]{"从相册选择", "恢复默认头像"}, (d, i) -> {
                    if (i == 1) { AccountPortrait.setCustom(this,key,""); rebuildDrawer(); return; }
                    avatarTarget = key;
                    Intent choose = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE);
                    try { startActivityForResult(choose, 610); }
                    catch (ActivityNotFoundException noPicker) { showMessageDialog("未找到相册", "请先启用系统文件选择器。"); }
                }).show();
    }

    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if (attachmentPanel.result(request,result,data)) return;
        if(result!=RESULT_OK || data==null)return;
        if(request==82){List<String> values=data.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS);if(values!=null&&!values.isEmpty())r.input.append(values.get(0));}
        if (request == 610 && data.getData() != null && avatarTarget != null) {
            final String key = avatarTarget;
            avatarTarget = null;
            diskExecutor.execute(() -> {
                try {
                    String file = PhotoParts.importPhoto(this,data.getData());
                    AccountPortrait.setCustom(this,key,file);
                    runOnUiThread(() -> { if (!isDestroyed()) rebuildDrawer(); });
                } catch (Exception e) { runOnUiThread(() -> Toast.makeText(this,"无法读取这张头像",Toast.LENGTH_SHORT).show()); }
            });
        }
    }

    private void importText(Uri uri) {
        final Models.Conversation target = currentConversation;
        final String importingAccount = modelsAccountKey;
        if (uri == null || !"content".equals(uri.getScheme())) return;
        diskExecutor.execute(()->{
            try(InputStream in=getContentResolver().openInputStream(uri);java.io.Reader reader=new java.io.InputStreamReader(in,StandardCharsets.UTF_8.newDecoder())){
                char[] buf=new char[4096];StringBuilder b=new StringBuilder();int n;
                while((n=reader.read(buf))!=-1){if(b.length()+n>60000)throw new java.io.IOException();b.append(buf,0,n);}
                runOnUiThread(()->{if(!isDestroyed() && chatVisible && target==currentConversation && importingAccount.equals(modelsAccountKey))r.input.append((r.input.length()>0?"\n":"")+b.toString());});
            }catch(Exception e){runOnUiThread(()->{if(!isDestroyed())showMessageDialog("无法导入","请选择不超过 6 万字的 UTF-8 文本文件。");});}
        });
    }
    private LinearLayout buildChatEmptyState() {
        LinearLayout box=Ui.column(this);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(26),dp(0),dp(26),dp(16));
        android.widget.ImageView logo=new android.widget.ImageView(this);
        logo.setImageResource(R.drawable.ic_launcher_foreground);
        logo.setColorFilter(0xff486bff);
        logo.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        box.addView(logo,Ui.lp(dp(86),dp(86)));
        TextView title=Ui.text(this,"欢迎回来，想从哪里开始？",25,Color.BLACK,true);
        title.setTypeface(Typeface.create("serif",Typeface.BOLD));
        title.setGravity(Gravity.CENTER);
        title.setMaxLines(1);
        title.setAutoSizeTextTypeUniformWithConfiguration(16,26,1,TypedValue.COMPLEX_UNIT_DIP);
        title.setTranslationY(-dp(3));
        logo.setTranslationY(dp(3));
        box.addView(title,Ui.lp(-1,dp(38)));
        return box;
    }
    private LinearLayout buildUsageBanner(){
        LinearLayout banner=Ui.column(this);
        banner.setPadding(dp(12),dp(8),dp(12),dp(8));
        banner.setBackground(Ui.roundRect(this,Ui.WARN_BG,14));
        banner.addView(Ui.text(this,"已达到用量上限",14,Ui.WARN_TEXT,true));
        LinearLayout actions = Ui.row(this);
        actions.setGravity(Gravity.END);
        LinearLayout.LayoutParams alp = Ui.matchWidth();
        alp.topMargin = Ui.dp(this, 8);
        TextView retry = Ui.text(this, "已查看，重试", 12.5f, Ui.WARN_TEXT, true);
        retry.setPadding(Ui.dp(this, 12), Ui.dp(this, 7), Ui.dp(this, 12), Ui.dp(this, 7));
        retry.setBackground(Ui.rippleRoundStroke(this, Ui.WHITE, 12, Ui.WARN_BORDER, 1));
        retry.setOnClickListener(v -> {
            usagePaused = false;
            updateComposer();
        });
        actions.addView(retry);
        TextView manage = Ui.text(this, "查看用量", 12.5f, Ui.ACCENT, true);
        manage.setPadding(Ui.dp(this, 12), Ui.dp(this, 7), Ui.dp(this, 12), Ui.dp(this, 7));
        manage.setBackground(Ui.rippleRound(this, Ui.WHITE, 12));
        LinearLayout.LayoutParams mlp = Ui.wrap();
        mlp.leftMargin = Ui.dp(this, 8);
        manage.setLayoutParams(mlp);
        manage.setOnClickListener(v -> showUsage());
        actions.addView(manage);
        banner.addView(actions, alp);
        return banner;
    }

    private LinearLayout buildDrawer() {
        LinearLayout drawer = Ui.column(this);
        drawer.setBackgroundColor(Color.WHITE);
        drawer.setClickable(true);
        r.search=new EditText(this);
        r.search.setSingleLine(true);
        r.search.setHint("搜索对话内容...");
        r.search.setHintTextColor(0xff878b91);
        r.search.setTextSize(TypedValue.COMPLEX_UNIT_DIP,21);
        r.search.setBackground(Ui.roundRect(this,0xfff5f5f5,27));
        r.search.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ds_find,0,0,0);
        r.search.setCompoundDrawableTintList(ColorStateList.valueOf(0xff888d91));
        r.search.setCompoundDrawablePadding(dp(8));
        r.search.setPadding(dp(15),0,dp(12),0);
        r.search.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        r.search.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int a,int b,int c){}
            public void onTextChanged(CharSequence s,int a,int b,int c){rebuildDrawer();}
            public void afterTextChanged(Editable e){}
        });
        LinearLayout.LayoutParams searchLp=Ui.lp(-1,dp(51.4f));
        searchLp.setMargins(dp(17),dp(13),dp(17),dp(5));
        drawer.addView(r.search,searchLp);

        ScrollView historyScroll = new ScrollView(this);
        historyScroll.setVerticalScrollBarEnabled(false);
        r.historyContainer = Ui.column(this);
        r.historyContainer.setPadding(0,0,0,dp(8));
        historyScroll.addView(r.historyContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        drawer.addView(historyScroll, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout accountRow = Ui.row(this);
        accountRow.setPadding(dp(17),0,dp(17),0);
        accountRow.setBackground(Ui.rippleRound(this, 0x00000000, 0));
        accountRow.setClickable(true);
        accountRow.setOnClickListener(v -> {
            closeDrawer();
            showAccountDialog();
        });
        portrait = new AccountPortrait(this);
        portrait.setOnClickListener(v -> {
            Models.Account a = auth.getActiveAccount();
            if (a != null) editAvatar(a.key);
        });
        accountRow.addView(portrait,Ui.lp(dp(38),dp(38)));
        LinearLayout accountCol = Ui.column(this);
        LinearLayout.LayoutParams aclp = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        aclp.leftMargin = Ui.dp(this, 8);
        r.drawerAccountLabel = Ui.text(this, "ChatGPT 账号", 20, Ui.TEXT, true);
        r.drawerAccountLabel.setSingleLine(true);
        r.drawerAccountLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        r.drawerAccountPlan = Ui.text(this, "登录", 12, Ui.TEXT_SECONDARY, false);
        r.drawerAccountPlan.setSingleLine(true);
        accountCol.addView(r.drawerAccountLabel);
        accountCol.addView(r.drawerAccountPlan);
        accountRow.addView(accountCol, aclp);
        ring = new QuotaRing(this, this::showUsage);
        meter = new PlanMeter(prefs,ring);
        LinearLayout.LayoutParams meterLp = Ui.lp(dp(44),dp(44));
        meterLp.rightMargin = dp(5);
        accountRow.addView(ring,meterLp);
        android.widget.ImageView dots=new android.widget.ImageView(this);
        dots.setImageResource(R.drawable.ds_dots);dots.setColorFilter(0xff888b92);
        dots.setContentDescription("设置");accountRow.addView(dots,Ui.lp(dp(22),dp(22)));
        drawer.addView(accountRow,Ui.lp(-1,dp(66.5f)));

        return drawer;
    }

    private FrameLayout buildProgressOverlay() {
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0x66000000);
        overlay.setClickable(true);
        overlay.setVisibility(View.GONE);

        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.roundRect(this, Ui.WHITE, 20));
        card.setPadding(Ui.dp(this, 24), Ui.dp(this, 24), Ui.dp(this, 24), Ui.dp(this, 16));
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setClickable(true);

        ProgressBar bar = new ProgressBar(this);
        bar.setIndeterminate(true);
        if (bar.getIndeterminateDrawable() != null) {
            bar.getIndeterminateDrawable().setColorFilter(Ui.ACCENT, android.graphics.PorterDuff.Mode.SRC_IN);
        }
        card.addView(bar, new LinearLayout.LayoutParams(Ui.dp(this, 34), Ui.dp(this, 34)));

        r.progressText = Ui.text(this, "正在准备安全登录…", 14, Ui.TEXT, false);
        r.progressText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams ptlp = Ui.matchWidth();
        ptlp.topMargin = Ui.dp(this, 14);
        card.addView(r.progressText, ptlp);

        r.progressCancel = Ui.text(this, "取消", 14, Ui.ACCENT, true);
        r.progressCancel.setGravity(Gravity.CENTER);
        r.progressCancel.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 8));
        r.progressCancel.setBackground(Ui.rippleRound(this, Ui.ACCENT_SOFT, 12));
        LinearLayout.LayoutParams pclp = Ui.matchWidth();
        pclp.topMargin = Ui.dp(this, 12);
        r.progressCancel.setLayoutParams(pclp);
        r.progressCancel.setOnClickListener(v -> cancelSignIn());
        card.addView(r.progressCancel);

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(Ui.dp(this, 288),
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        overlay.addView(card, clp);
        return overlay;
    }

    // ---------------------------------------------------------------------
    // Main state rendering
    // ---------------------------------------------------------------------

    private void renderMainState() {
        Models.Account active = auth.getActiveAccount();
        boolean signedIn = active != null && active.hasTokens();
        boolean plan = signedIn && active.planEnabled();
        chatVisible = plan;

        r.voiceCall.setVisibility(plan ? View.VISIBLE : View.GONE);
        r.audio.setVisibility(plan ? View.VISIBLE : View.GONE);
        r.menuBtn.setVisibility(plan ? View.VISIBLE : View.GONE);
        r.newChatTopBtn.setVisibility(plan ? View.VISIBLE : View.GONE);
        r.composerArea.setVisibility(plan ? View.VISIBLE : View.GONE);
        if (!plan) {
            photoStrip.bind("",null);
            closeAttachments();
            drafts.bind("", null);
            r.chatScroll.followLatest();
        }

        if (plan) {
            r.authScroll.setVisibility(View.GONE);
            if (!active.key.equals(modelsAccountKey)) {
                modelsAccountKey = active.key;
                models.clear();
                selectedModel = null;
                loadingModels = false;
                refreshModels();
            }
            updateModelChip();
            rebuildChat();
            updateComposer();
            if (models.isEmpty() && !loadingModels) {
                refreshModels();
            }
        } else {
            r.chatScroll.setVisibility(View.GONE);
            r.emptyState.setVisibility(View.GONE);
            r.authScroll.setVisibility(View.VISIBLE);
            if (signedIn) {
                renderPlanDisabledState(active);
            } else {
                renderSignedOutState(active);
            }
        }
        rebuildDrawer();
    }

    private void renderSignedOutState(Models.Account active) {
        r.authContainer.removeAllViews();
        addBrandHeader("");

        List<Models.Account> accounts = sortedAccounts();
        if (accounts.isEmpty()) {
            TextView cta = primaryButton("使用 ChatGPT 登录");
            cta.setOnClickListener(v -> startSignIn(null, false));
            LinearLayout.LayoutParams lp = Ui.matchWidth();
            lp.topMargin = Ui.dp(this, 26);
            r.authContainer.addView(cta, lp);
        } else {
            TextView label = Ui.text(this, "选择已保存的 ChatGPT 账号", 13, Ui.TEXT_SECONDARY, true);
            LinearLayout.LayoutParams llp = Ui.matchWidth();
            llp.topMargin = Ui.dp(this, 22);
            r.authContainer.addView(label, llp);
            for (final Models.Account a : accounts) {
                boolean isActive = active != null && active.key.equals(a.key);
                LinearLayout row = Ui.column(this);
                row.setBackground(Ui.rippleRoundStroke(this, Ui.BG, 16, isActive ? Ui.ACCENT : Ui.DIVIDER,
                        isActive ? 1.5f : 1));
                row.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
                LinearLayout.LayoutParams rlp = Ui.matchWidth();
                rlp.topMargin = Ui.dp(this, 10);
                row.setLayoutParams(rlp);
                TextView name = Ui.text(this, a.displayLabel(), 15, Ui.TEXT, true);
                name.setSingleLine(true);
                name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                row.addView(name);
                String sub = a.email != null && !a.email.isEmpty() && !a.email.equals(a.displayLabel())
                        ? a.email + " · 已保存，点击登录" : "已保存，点击登录";
                TextView subView = Ui.text(this, sub, 12.5f, Ui.TEXT_SECONDARY, false);
                LinearLayout.LayoutParams slp = Ui.matchWidth();
                slp.topMargin = Ui.dp(this, 3);
                row.addView(subView, slp);
                row.setOnClickListener(v -> startSignIn(a, false));
                r.authContainer.addView(row);
            }
            TextView add = secondaryButton("添加其他 ChatGPT 账号");
            add.setOnClickListener(v -> startSignIn(null, false));
            LinearLayout.LayoutParams alp = Ui.matchWidth();
            alp.topMargin = Ui.dp(this, 16);
            r.authContainer.addView(add, alp);
            TextView note = Ui.text(this, "登录通过系统浏览器完成；不接入 API Key，不产生额外订阅费用。",
                    12.5f, Ui.TEXT_SECONDARY, false);
            note.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams nlp = Ui.matchWidth();
            nlp.topMargin = Ui.dp(this, 12);
            r.authContainer.addView(note, nlp);
        }
    }

    private void renderPlanDisabledState(Models.Account active) {
        r.authContainer.removeAllViews();
        addBrandHeader("ChatGPT 会员额度未启用");
        TextView explain = Ui.text(this,
                "请重新授权后再开始对话。",
                14, Ui.TEXT_SECONDARY, false);
        explain.setGravity(Gravity.CENTER);
        explain.setLineSpacing(0f, 1.35f);
        LinearLayout.LayoutParams elp = Ui.matchWidth();
        elp.topMargin = Ui.dp(this, 16);
        r.authContainer.addView(explain, elp);

        TextView enable = primaryButton("启用 ChatGPT 会员额度");
        enable.setOnClickListener(v -> startSignIn(active, true));
        LinearLayout.LayoutParams enlp = Ui.matchWidth();
        enlp.topMargin = Ui.dp(this, 22);
        r.authContainer.addView(enable, enlp);

        TextView switchAccount = secondaryButton("切换账号");
        switchAccount.setOnClickListener(v -> showAccountDialog());
        LinearLayout.LayoutParams swlp = Ui.matchWidth();
        swlp.topMargin = Ui.dp(this, 10);
        r.authContainer.addView(switchAccount, swlp);

        LinearLayout links = Ui.row(this);
        links.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams llp = Ui.matchWidth();
        llp.topMargin = Ui.dp(this, 16);
        TextView manage = linkText("查看用量");
        manage.setOnClickListener(v -> showUsage());
        links.addView(manage);
        TextView sep = Ui.text(this, "  ·  ", 12.5f, Ui.TEXT_MUTED, false);
        links.addView(sep);
        TextView signOut = linkText("退出登录");
        signOut.setOnClickListener(v -> confirmSignOut(active));
        links.addView(signOut);
        r.authContainer.addView(links, llp);

    }

    private void addBrandHeader(String subtitle) {
        TextView mark = Ui.text(this, "G", 26, Ui.WHITE, true);
        mark.setGravity(Gravity.CENTER);
        mark.setBackground(Ui.roundRect(this, Ui.ACCENT, 18));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(Ui.dp(this, 60), Ui.dp(this, 60));
        mlp.topMargin = Ui.dp(this, 12);
        r.authContainer.addView(mark, mlp);

        TextView title = Ui.text(this, "GPT", 25, Ui.TEXT, true);
        LinearLayout.LayoutParams tlp = Ui.wrap();
        tlp.topMargin = Ui.dp(this, 14);
        r.authContainer.addView(title, tlp);

        if (subtitle.isEmpty()) return;
        TextView sub = Ui.text(this, subtitle, 13.5f, Ui.TEXT_SECONDARY, false);
        sub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams slp = Ui.matchWidth();
        slp.topMargin = Ui.dp(this, 6);
        r.authContainer.addView(sub, slp);
    }

    private TextView primaryButton(String label) {
        TextView b = Ui.text(this, label, 15, Ui.WHITE, true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(Ui.dp(this, 18), Ui.dp(this, 14), Ui.dp(this, 18), Ui.dp(this, 14));
        b.setBackground(Ui.rippleRound(this, Ui.TEXT, 16));
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    private TextView secondaryButton(String label) {
        TextView b = Ui.text(this, label, 14, Ui.TEXT, true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(Ui.dp(this, 16), Ui.dp(this, 13), Ui.dp(this, 16), Ui.dp(this, 13));
        b.setBackground(Ui.rippleRoundStroke(this, Ui.BG, 16, Ui.DIVIDER, 1));
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    private TextView linkText(String label) {
        TextView t = Ui.text(this, label, 12.5f, Ui.ACCENT, true);
        t.setPadding(Ui.dp(this, 6), Ui.dp(this, 6), Ui.dp(this, 6), Ui.dp(this, 6));
        t.setClickable(true);
        t.setFocusable(true);
        return t;
    }

    // ---------------------------------------------------------------------
    // Chat rendering
    // ---------------------------------------------------------------------

    private void rebuildChat() {
        activeAssistantText = null;
        if (chatVisible) drafts.bind(modelsAccountKey, currentConversation);
        if (chatVisible) photoStrip.bind(modelsAccountKey, currentConversation);
        if (displayedChat != currentConversation || currentConversation == null) {
            displayedChat = currentConversation;
            r.chatScroll.followLatest();
        }
        if (!chatVisible) {
            r.chatScroll.setVisibility(View.GONE);
            r.emptyState.setVisibility(View.GONE);
            return;
        }
        r.chatContainer.removeAllViews();
        if (currentConversation == null || currentConversation.messages.isEmpty()) {
            r.chatScroll.setVisibility(View.GONE);
            r.emptyState.setVisibility(View.VISIBLE);
            return;
        }
        r.emptyState.setVisibility(View.GONE);
        r.chatScroll.setVisibility(View.VISIBLE);
        for (Models.Message m : currentConversation.messages) {
            addMessageView(m);
        }
        View spacer = new View(this);
        r.chatContainer.addView(spacer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 10)));
    }

    private void addMessageView(final Models.Message m) {
        if (m.isUser()) {
            photoStrip.addHistoryImages(r.chatContainer,m.photos);
            if (m.content.isEmpty()) return;
            LinearLayout row = Ui.row(this);
            row.setGravity(Gravity.END);
            LinearLayout.LayoutParams rlp = Ui.matchWidth();
            rlp.bottomMargin = Ui.dp(this, 14);
            row.setLayoutParams(rlp);

            TextView bubble = Ui.text(this, m.content, 15, Ui.TEXT, false);
            bubble.setTextIsSelectable(true);
            bubble.setLineSpacing(0f, 1.28f);
            bubble.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10));
            bubble.setBackground(Ui.roundRect(this, Ui.USER_BUBBLE, 18));
            int maxW = Math.round(getResources().getDisplayMetrics().widthPixels * 0.80f);
            bubble.setMaxWidth(maxW);
            row.addView(bubble, Ui.wrap());
            r.chatContainer.addView(row);
            return;
        }

        LinearLayout outer = Ui.row(this);
        outer.setGravity(Gravity.TOP);
        LinearLayout.LayoutParams olp = Ui.matchWidth();
        olp.bottomMargin = Ui.dp(this, 18);
        outer.setLayoutParams(olp);

        android.widget.ImageView avatar = new android.widget.ImageView(this);
        avatar.setImageResource(R.drawable.ic_launcher_foreground);
        avatar.setColorFilter(Ui.ACCENT);
        avatar.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
        avatar.setScaleX(2.05f);
        avatar.setScaleY(2.05f);
        LinearLayout.LayoutParams avlp = Ui.lp(dp(23), dp(23));
        avlp.topMargin = dp(2);
        avlp.rightMargin = dp(9);
        outer.addView(avatar, avlp);

        LinearLayout col = Ui.column(this);
        LinearLayout.LayoutParams clp = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);

        boolean streaming = Models.STATUS_STREAMING.equals(m.status) && m == activeAssistantMessage;
        if (streaming) {
            activeAssistantText = Ui.text(this, "", 16, Ui.TEXT, false);
            activeAssistantText.setLineSpacing(0f, 1.3f);
            activeAssistantText.setText(replyBuffer.length() == 0 ? "正在回复…" : replyBuffer.toString() + "▍");
            col.addView(activeAssistantText, Ui.matchWidth());
        } else if (m.content != null && !m.content.isEmpty()) {
            col.addView(ReplyView.build(this, m.content, this::copyText), Ui.matchWidth());
        }

        if (Models.STATUS_ERROR.equals(m.status) && m.errorTitle != null && !m.errorTitle.isEmpty()) {
            LinearLayout card = buildErrorCard(m);
            LinearLayout.LayoutParams cardLp = Ui.matchWidth();
            cardLp.topMargin = m.content.isEmpty() ? 0 : Ui.dp(this, 8);
            col.addView(card, cardLp);
        } else if (Models.STATUS_STOPPED.equals(m.status)) {
            LinearLayout footer = Ui.row(this);
            LinearLayout.LayoutParams flp = Ui.matchWidth();
            flp.topMargin = Ui.dp(this, 4);
            TextView stopped = Ui.text(this, "已停止生成", 11.5f, Ui.TEXT_MUTED, false);
            footer.addView(stopped);
            if (canRetry(m)) footer.addView(smallActionButton("重新生成", false, v -> retryLast(m)));
            if (!m.content.isEmpty()) {
                footer.addView(buildCopyButton(m));
            }
            col.addView(footer, flp);
        } else if (Models.STATUS_DONE.equals(m.status) && !m.content.isEmpty()) {
            LinearLayout footer = Ui.row(this);
            LinearLayout.LayoutParams flp = Ui.matchWidth();
            flp.topMargin = Ui.dp(this, 2);
            footer.addView(buildCopyButton(m));
            col.addView(footer, flp);
        }
        outer.addView(col, clp);
        r.chatContainer.addView(outer);
    }

    private LinearLayout buildErrorCard(final Models.Message m) {
        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.roundRectStroke(this, Ui.ERROR_BG, 14, Ui.ERROR_BORDER, 1));
        card.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));

        TextView title = Ui.text(this, m.errorTitle, 13.5f, Ui.ERROR_TEXT, true);
        card.addView(title);
        if (m.errorDetail != null && !m.errorDetail.isEmpty()) {
            TextView detail = Ui.text(this, m.errorDetail, 12.5f, Ui.ERROR_TEXT, false);
            detail.setLineSpacing(0f, 1.3f);
            LinearLayout.LayoutParams dlp = Ui.matchWidth();
            dlp.topMargin = Ui.dp(this, 4);
            card.addView(detail, dlp);
        }
        StringBuilder meta = new StringBuilder();
        if (m.errorCode != null && !m.errorCode.isEmpty()) {
            meta.append(m.errorCode);
        }
        if (m.requestId != null && !m.requestId.isEmpty()) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append("请求 ID: ").append(m.requestId);
        }
        if (meta.length() > 0) {
            card.setOnLongClickListener(v -> {
                showMessageDialog("错误详情", meta.toString());
                return true;
            });
        }

        String recovery = m.recovery == null ? "" : m.recovery;
        LinearLayout actions = Ui.row(this);
        LinearLayout.LayoutParams alp = Ui.matchWidth();
        alp.topMargin = Ui.dp(this, 8);
        if (ApiException.Recovery.USAGE_LIMIT.name().equals(recovery)
                || ApiException.Recovery.NOT_ELIGIBLE.name().equals(recovery)) {
            actions.addView(smallActionButton("查看用量", true, v -> showUsage()));
        }
        if (ApiException.Recovery.REAUTH.name().equals(recovery)) {
            actions.addView(smallActionButton("重新登录", true, v -> {
                Models.Account active = auth.getActiveAccount();
                startSignIn(active, false);
            }));
        }
        if (ApiException.Recovery.SCOPE_NOT_AUTHORIZED.name().equals(recovery)
                || "plan_scope_missing".equals(m.errorCode)) {
            actions.addView(smallActionButton("启用会员额度", true, v -> {
                Models.Account active = auth.getActiveAccount();
                startSignIn(active, true);
            }));
        }
        if (actions.getChildCount() == 0 && canRetry(m)) {
            actions.addView(smallActionButton("重试", false, v -> retryLast(m)));
        }
        if (actions.getChildCount() > 0) card.addView(actions, alp);
        return card;
    }

    private TextView smallActionButton(String label, boolean primary, View.OnClickListener click) {
        TextView b = Ui.text(this, label, 12.5f, primary ? Ui.WHITE : Ui.TEXT, true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(Ui.dp(this, 12), Ui.dp(this, 7), Ui.dp(this, 12), Ui.dp(this, 7));
        b.setBackground(Ui.rippleRound(this, primary ? Ui.ACCENT : Ui.BG, 12));
        b.setClickable(true);
        b.setFocusable(true);
        b.setOnClickListener(click);
        return b;
    }

    private TextView buildCopyButton(final Models.Message m) {
        TextView copy = Ui.text(this, "复制", 11.5f, Ui.TEXT_MUTED, false);
        copy.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_copy, 0, 0, 0);
        copy.setCompoundDrawableTintList(ColorStateList.valueOf(Ui.TEXT_MUTED));
        copy.setCompoundDrawablePadding(Ui.dp(this, 3));
        copy.setGravity(Gravity.CENTER_VERTICAL);
        copy.setPadding(Ui.dp(this, 6), Ui.dp(this, 6), Ui.dp(this, 8), Ui.dp(this, 6));
        copy.setBackground(Ui.rippleRound(this, 0x00000000, 8));
        LinearLayout.LayoutParams lp = Ui.wrap();
        lp.leftMargin = Ui.dp(this, 6);
        copy.setLayoutParams(lp);
        copy.setOnClickListener(v -> copyText(m.content));
        return copy;
    }

    private void copyText(String text) {
        if (text == null || text.isEmpty()) return;
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("GPT", text));
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
        }
    }


    // ---------------------------------------------------------------------
    // Drawer
    // ---------------------------------------------------------------------

    private float downX,downY;
    private boolean swiping;
    @Override public boolean dispatchTouchEvent(android.view.MotionEvent e){
        if(r!=null && chatVisible && !signingIn){
            float x=e.getX(),y=e.getY(),dx=x-downX;
            switch(e.getActionMasked()){
                case 0:
                    downX=x; downY=y; swiping=false;
                    codeGesture = !drawerOpen && r.chatScroll.onCodeBlock(e);
                    break;
                case 2:
                    if(!swiping && !codeGesture && Math.abs(dx)>dp(16) && Math.abs(dx)>2*Math.abs(y-downY) && (drawerOpen?dx<0:dx>0&&downY<r.composerArea.getTop())){
                        swiping=true;android.view.MotionEvent cancel=android.view.MotionEvent.obtain(e);cancel.setAction(3);super.dispatchTouchEvent(cancel);cancel.recycle();
                        r.drawer.animate().cancel();r.mainRoot.animate().cancel();r.scrim.animate().cancel();r.scrim.setVisibility(View.VISIBLE);
                    }
                    if(swiping){float at=Math.max(0,Math.min(drawerWidth,(drawerOpen?drawerWidth:0)+dx));r.drawer.setTranslationX(at-drawerWidth);r.mainRoot.setTranslationX(at);r.scrim.setAlpha(at/drawerWidth);return true;}break;
                case 1:case 3:if(swiping){swiping=false;boolean show=e.getActionMasked()==3?drawerOpen:drawerOpen?dx>-drawerWidth*.24:dx>drawerWidth*.24;if(show)openDrawer();else{drawerOpen=true;closeDrawer();}return true;}break;
            }
        }
        return super.dispatchTouchEvent(e);
    }
    private boolean oldest;
    private void openDrawer() {
        closeAttachments();
        rebuildDrawer();
        drawerOpen = true;
        if (meter != null && meter.refreshDue()) openUsagePage(true);
        r.scrim.setVisibility(View.VISIBLE);
        r.scrim.setBackgroundColor(0xb3ffffff);
        r.mainRoot.setBackground(Ui.roundRect(this,Color.WHITE,38));
        r.mainRoot.setClipToOutline(true);
        r.mainRoot.setElevation(dp(10));
        r.scrim.setTranslationZ(dp(11)); r.scrim.setOutlineProvider(null);
        r.drawer.setTranslationZ(dp(12)); r.drawer.setOutlineProvider(null);
        r.progressOverlay.setTranslationZ(dp(13)); r.progressOverlay.setOutlineProvider(null);
        r.mainRoot.animate().translationX(drawerWidth+dp(9)).translationY(dp(11)).setDuration(200).start();
        r.scrim.animate().alpha(1f).setDuration(180).start();
        r.drawer.animate().translationX(0f).setDuration(200).start();
    }

    private void closeDrawer() {
        if (!drawerOpen) return;
        drawerOpen = false;
        ring.dismiss();
        r.mainRoot.animate().translationX(0).translationY(0).setDuration(180).withEndAction(()->{if(!drawerOpen){r.mainRoot.setElevation(0);r.mainRoot.setClipToOutline(false);r.mainRoot.setBackgroundColor(Color.WHITE);}}).start();
        if(r.search.hasFocus()){r.search.clearFocus();getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(r.search.getWindowToken(),0);}
        r.drawer.animate().translationX(-drawerWidth).setDuration(180)
                .withEndAction(() -> {
                    if (!drawerOpen) r.scrim.setVisibility(View.GONE);
                }).start();
        r.scrim.animate().alpha(0f).setDuration(180).start();
        if (r.search.length() > 0) r.search.setText("");
    }

    private List<Models.Account> sortedAccounts() {
        List<Models.Account> list = auth.getAccounts();
        Collections.sort(list, (a, b) -> Long.compare(b.lastUsedAtMs, a.lastUsedAtMs));
        return list;
    }

    private void rebuildDrawer() {
        if (r == null || r.historyContainer == null) return;
        r.historyContainer.removeAllViews();
        List<Models.Conversation> sorted = new ArrayList<>(conversations);
        Collections.sort(sorted, (a, b) -> Long.compare(b.updatedAt, a.updatedAt));
        String q=r.search.getText().toString().trim().toLowerCase(java.util.Locale.ROOT);
        if(!q.isEmpty())sorted.removeIf(c->{if(c.title!=null&&c.title.toLowerCase(java.util.Locale.ROOT).contains(q))return false;for(Models.Message m:c.messages)if(m.content!=null&&m.content.toLowerCase(java.util.Locale.ROOT).contains(q))return false;return true;});
        if (oldest) Collections.reverse(sorted);
        // A stable sort keeps the selected date order within both sections.
        Collections.sort(sorted, (a, b) -> Boolean.compare(isPinned(b), isPinned(a)));
        if (sorted.isEmpty()) {
            TextView empty = Ui.text(this, q.isEmpty()?"暂无对话":"没有找到相关对话", 13, Ui.TEXT_MUTED, false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(Ui.dp(this, 12), Ui.dp(this, 28), Ui.dp(this, 12), Ui.dp(this, 28));
            r.historyContainer.addView(empty, Ui.matchWidth());
        } else {
            String last="";
            java.util.Calendar midnight=java.util.Calendar.getInstance();midnight.set(java.util.Calendar.HOUR_OF_DAY,0);midnight.set(java.util.Calendar.MINUTE,0);midnight.set(java.util.Calendar.SECOND,0);midnight.set(java.util.Calendar.MILLISECOND,0);
            for (final Models.Conversation c : sorted) {
                long age=midnight.getTimeInMillis()-c.updatedAt;
                String group=age<=0?"今天":age<=86400000L?"昨天":age<=6*86400000L?"7天内":age<=29*86400000L?"30天内":"更早";
                if (isPinned(c)) group = "置顶";
                if(!last.equals(group)){
                    LinearLayout bar=Ui.row(this);bar.setPadding(dp(23.7f),0,dp(8),0);
                    TextView date=Ui.text(this,group,19,0xff898c92,true);bar.addView(date,Ui.lp(0,-2,1));
                    if(last.isEmpty()){ImageButton sort=Ui.iconButton(this,R.drawable.ds_list,0xff999da1,"排序",51);sort.setPadding(dp(17),dp(17),dp(17),dp(17));sort.setOnClickListener(v->{oldest=!oldest;rebuildDrawer();});bar.addView(sort);}
                    r.historyContainer.addView(bar,Ui.lp(-1,dp(39)));last=group;
                }
                boolean active = currentConversation != null && currentConversation.id.equals(c.id);
                LinearLayout row = Ui.row(this);
                row.setPadding(dp(23.7f),0,dp(23.7f),0);row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackground(new android.graphics.drawable.RippleDrawable(
                        ColorStateList.valueOf(0x1F000000),
                        Ui.roundRect(this, active ? Ui.ACCENT_SOFT : 0x00000000, 12), null));
                LinearLayout.LayoutParams rlp = Ui.matchWidth();
                rlp.height=dp(57.1f);rlp.bottomMargin=dp(2.3f);
                row.setLayoutParams(rlp);

                LinearLayout col = Ui.column(this);
                LinearLayout.LayoutParams clp = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                TextView title = Ui.text(this, c.title, 21, Color.BLACK, false);
                title.setSingleLine(true);
                title.setEllipsize(android.text.TextUtils.TruncateAt.END);
                col.addView(title, Ui.matchWidth());
                row.addView(col, clp);

                row.setOnClickListener(v -> {
                    closeDrawer();
                    switchConversation(c);
                });
                row.setOnLongClickListener(v -> {
                    showHistoryActions(c);
                    return true;
                });
                r.historyContainer.addView(row);
            }
        }
        Models.Account active = auth.getActiveAccount();
        portrait.bind(active);
        meter.bind(active);
        if (active != null) {
            r.drawerAccountLabel.setText(active.displayLabel());
            r.drawerAccountPlan.setText(active.hasTokens() ? "未启用会员额度" : "重新登录");
        } else {
            r.drawerAccountLabel.setText("ChatGPT 账号");
            r.drawerAccountPlan.setText("登录");
        }
        r.drawerAccountPlan.setVisibility(active != null && active.hasTokens() && active.planEnabled() ? View.GONE : View.VISIBLE);
    }

    // ---------------------------------------------------------------------
    // Composer
    // ---------------------------------------------------------------------

    private void updateComposer() {
        if (!chatVisible) {
            r.composerArea.setVisibility(View.GONE);
            return;
        }
        r.composerArea.setVisibility(View.VISIBLE);
        r.usageBanner.setVisibility(usagePaused ? View.VISIBLE : View.GONE);
        boolean streaming = coordinator.isStreaming();
        boolean voice = voiceMode();
        r.sendBtn.setImageResource(voice?R.drawable.ds_voice:streaming?R.drawable.ic_stop:R.drawable.ds_up);
        r.sendBtn.setContentDescription(voice?"语音输入":streaming?"停止生成":"发送");
        r.sendBtn.setColorFilter(voice?Color.BLACK:Color.WHITE);
        r.sendBtn.setBackground(Ui.rippleCircle(this,voice?Color.TRANSPARENT:streaming?Ui.TEXT:Ui.ACCENT));
        r.sendBtn.setEnabled(voice||streaming||canSend());
        r.sendBtn.setAlpha(r.sendBtn.isEnabled()?1f:0.4f);
        r.input.setHint(usagePaused?"已达到用量上限":"发消息或按住说话");
        r.input.setEnabled(true);
    }

    private boolean canSend() {
        if (!chatVisible || usagePaused || coordinator.isStreaming()) return false;
        Models.Account active = auth.getActiveAccount();
        if (active == null || !active.hasTokens() || !active.planEnabled()) return false;
        if (selectedModel == null || loadingModels) return false;
        return !photoStrip.busy() && (photoStrip.hasPhotos() || r.input.getText().toString().trim().length() > 0);
    }

    private String effortKey(Models.ModelInfo model) {
        return "effort_" + modelsAccountKey + ":" + model.slug;
    }

    private String selectedEffort() {
        if (selectedModel == null) return "";
        return selectedModel.resolveEffort(prefs.getString(effortKey(selectedModel), ""));
    }

    private static String effortLabel(String value) {
        switch (value) {
            case "": return "跟随模型";
            case "none": return "关闭";
            case "minimal": return "最低";
            case "low": return "低";
            case "medium": return "中";
            case "high": return "高";
            case "xhigh": return "极高";
            case "max": return "最大";
            case "ultra": return "超高";
            case "persistent": return "持续";
            default: return value;
        }
    }

    private void updateModelChip() {
        String current = selectedModel == null ? "" : selectedModel.displayName;
        r.modelChip.setText(current.isEmpty() ? (loadingModels ? "加载中…" : "选择模型") : current);
        r.modelChip.setContentDescription(current.isEmpty() ? "更换模型" : "更换模型，当前为" + current);
        r.modelChip.setTooltipText(current);
        String effort = selectedEffort();
        String label = effortLabel(effort);
        if (effort.isEmpty() && selectedModel != null && !selectedModel.defaultEffort.isEmpty()) {
            label = "默认·" + effortLabel(selectedModel.defaultEffort);
        }
        boolean adjustable = selectedModel != null && !selectedModel.efforts.isEmpty();
        r.effortChip.setText(label);
        r.effortChip.setContentDescription("思考程度，当前为" + label);
        r.effortChip.setAlpha(adjustable && !loadingModels ? 1f : 0.55f);
    }

    private void showEffortDialog() {
        final Models.ModelInfo model = selectedModel;
        if (loadingModels || model == null) {
            showModelDialog();
            return;
        }
        if (model.efforts.isEmpty()) {
            Toast.makeText(this, "当前模型未提供可选档位，使用模型默认值", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] names = new String[model.efforts.size() + 1];
        names[0] = model.defaultEffort.isEmpty() ? "跟随模型" : "跟随模型（" + effortLabel(model.defaultEffort) + "）";
        for (int i = 0; i < model.efforts.size(); i++) names[i + 1] = effortLabel(model.efforts.get(i));
        int checked = model.efforts.indexOf(selectedEffort()) + 1;
        new AlertDialog.Builder(this)
                .setTitle("思考程度")
                .setSingleChoiceItems(names, checked, (dialog, position) -> {
                    dialog.dismiss();
                    if (selectedModel != model) return;
                    SharedPreferences.Editor editor = prefs.edit();
                    if (position == 0) editor.remove(effortKey(model));
                    else editor.putString(effortKey(model), model.efforts.get(position - 1));
                    editor.apply();
                    updateModelChip();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void sendMessage() {
        if (coordinator.isStreaming()) return;
        Models.Account active = auth.getActiveAccount();
        if (active == null || !active.hasTokens()) {
            renderMainState();
            return;
        }
        if (!active.planEnabled()) {
            renderMainState();
            return;
        }
        if (usagePaused) {
            r.usageBanner.setVisibility(View.VISIBLE);
            return;
        }
        if (selectedModel == null) {
            if (loadingModels) {
                Toast.makeText(this, "正在加载模型列表，请稍候", Toast.LENGTH_SHORT).show();
            } else {
                refreshModels();
            }
            return;
        }
        String text = r.input.getText() == null ? "" : r.input.getText().toString().trim();
        if (photoStrip.busy() || (text.isEmpty() && !photoStrip.hasPhotos())) return;
        closeAttachments();

        long now = System.currentTimeMillis();
        if (currentConversation == null) {
            Models.Conversation c = new Models.Conversation();
            c.id = UUID.randomUUID().toString();
            c.title = text.isEmpty() ? "图片对话" : Ui.titleFrom(text);
            c.createdAt = now;
            c.updatedAt = now;
            conversations.add(c);
            currentConversation = c;
        }
        if (currentConversation.title == null || currentConversation.title.isEmpty()
                || "新对话".equals(currentConversation.title)) {
            currentConversation.title = text.isEmpty() ? "图片对话" : Ui.titleFrom(text);
        }
        Models.Message user = new Models.Message(Models.ROLE_USER, text, Models.STATUS_DONE, now);
        photoStrip.attachTo(user);
        currentConversation.messages.add(user);
        drafts.clearSent();
        startAnswer();
    }

    private boolean canRetry(Models.Message failed) {
        if (currentConversation == null || failed == null || failed.isUser()) return false;
        List<Models.Message> messages = currentConversation.messages;
        int i = messages.size() - 1;
        return i > 0 && messages.get(i) == failed && messages.get(i-1).isUser()
                && (Models.STATUS_ERROR.equals(failed.status) || Models.STATUS_STOPPED.equals(failed.status))
                && (failed.content == null || failed.content.isEmpty());
    }

    private void retryLast(Models.Message failed) {
        if (coordinator.isStreaming() || !canRetry(failed) || !chatVisible || usagePaused) return;
        if (selectedModel == null || loadingModels) { showModelDialog(); return; }
        Models.Account account = auth.getActiveAccount();
        if (account == null || !account.key.equals(modelsAccountKey) || !account.hasTokens() || !account.planEnabled()) {
            renderMainState();
            return;
        }
        // Reuse the original question, keeping any unsent text in the composer intact.
        currentConversation.messages.remove(currentConversation.messages.size() - 1);
        startAnswer();
    }

    private void startAnswer() {
        long now = System.currentTimeMillis();
        List<Models.Message> history = new ArrayList<>();
        List<Models.Message> turns = currentConversation.messages;
        for (int i = 0; i < turns.size(); i++) {
            Models.Message m = turns.get(i);
            if ((m.content == null || m.content.isEmpty()) && m.photos.isEmpty()) continue;
            if (Models.STATUS_ERROR.equals(m.status)) continue;
            if (m.isUser() && i + 1 < turns.size()) {
                Models.Message answer = turns.get(i + 1);
                if (Models.STATUS_ERROR.equals(answer.status) ||
                        (Models.STATUS_STOPPED.equals(answer.status) && answer.content.isEmpty())) continue;
            }
            history.add(m);
        }
        Models.Message assistant = new Models.Message(Models.ROLE_ASSISTANT, "", Models.STATUS_STREAMING, now);
        turns.add(assistant);
        currentConversation.updatedAt = now;
        replyBuffer.setLength(0);
        r.chatScroll.followLatest();
        activeStreamConversation = currentConversation;
        activeAssistantMessage = assistant;
        lastStreamSaveMs = 0;
        rebuildChat();
        rebuildDrawer();
        saveChatsAsync();
        updateComposer();
        coordinator.start(currentConversation, assistant, history, selectedModel, selectedEffort(), chatCallback);
        updateComposer();
    }

    private void paintStream() {
        paintPending = false;
        if (activeAssistantMessage == null || isDestroyed()) return;
        if (activeAssistantText != null) activeAssistantText.setText(replyBuffer.toString() + "▍");
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastStreamSaveMs > 1200L) {
            lastStreamSaveMs = now;
            activeAssistantMessage.content = replyBuffer.toString();
            saveChatsAsync();
        }
    }

    private final ChatCoordinator.Callback chatCallback = new ChatCoordinator.Callback() {
        @Override
        public void onDelta(Models.Conversation conversation, Models.Message assistant, String delta) {
            if (conversation != currentConversation || assistant != activeAssistantMessage) return;
            if (!Models.STATUS_STREAMING.equals(assistant.status)) return;
            if (isDestroyed()) return;
            replyBuffer.append(delta);
            if (!paintPending) {
                paintPending = true;
                mainHandler.postDelayed(paintReply, 48L);
            }
        }

        @Override
        public void onFinished(Models.ChatOutcome outcome) {
            mainHandler.removeCallbacks(paintReply);
            paintPending = false;
            replyBuffer.setLength(0);
            if (isDestroyed()) return;
            activeAssistantMessage = null;
            activeStreamConversation = null;
            activeAssistantText = null;
            Models.Message m = outcome.assistant;
            if (m != null) {
                m.content = outcome.fullText == null ? "" : outcome.fullText;
                m.status = outcome.status;
                m.errorTitle = outcome.errorTitle == null ? "" : outcome.errorTitle;
                m.errorDetail = outcome.errorDetail == null ? "" : outcome.errorDetail;
                m.errorCode = outcome.errorCode == null ? "" : outcome.errorCode;
                m.requestId = outcome.requestId == null ? "" : outcome.requestId;
                m.recovery = outcome.recovery == null ? "" : outcome.recovery.name();
            }
            if (outcome.conversation != null) {
                outcome.conversation.updatedAt = System.currentTimeMillis();
            }
            if (outcome.usageLimit) {
                usagePaused = true;
            }
            saveChatsAsync();
            rebuildDrawer();

            if (outcome.reauthRequired) {
                afterStopAction = null;
                handleReauthRequired();
                return;
            }
            if (outcome.conversation == currentConversation) {
                rebuildChat();
                updateComposer();
            }
            Runnable next = afterStopAction;
            afterStopAction = null;
            if (next != null) next.run();
        }
    };

    private void stopThen(Runnable action) {
        if (coordinator.isStreaming()) {
            afterStopAction = action;
            coordinator.stop();
            updateComposer();
        } else {
            action.run();
        }
    }

    private void newChat() {
        currentConversation = null;
        rebuildChat();
        updateComposer();
        rebuildDrawer();
        if (chatVisible && models.isEmpty() && !loadingModels) refreshModels();
    }

    private void switchConversation(final Models.Conversation conv) {
        stopThen(() -> {
            currentConversation = conv;
            rebuildChat();
            updateComposer();
            rebuildDrawer();
        });
    }

    private boolean isPinned(Models.Conversation conversation) {
        return prefs.getBoolean("pinned_" + conversation.id, false);
    }

    private void showHistoryActions(final Models.Conversation conversation) {
        String pin = isPinned(conversation) ? "取消置顶" : "置顶";
        new AlertDialog.Builder(this)
                .setItems(new String[]{pin, "重命名", "删除对话"}, (dialog, which) -> {
                    if (which == 0) {
                        prefs.edit().putBoolean("pinned_" + conversation.id, !isPinned(conversation)).apply();
                        rebuildDrawer();
                        ((ScrollView)r.historyContainer.getParent()).scrollTo(0, 0);
                    } else if (which == 1) {
                        renameConversation(conversation);
                    } else {
                        confirmDeleteConversation(conversation);
                    }
                }).show();
    }

    private void renameConversation(final Models.Conversation conversation) {
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setText(conversation.title);
        field.selectAll();
        LinearLayout box = Ui.column(this);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(field, Ui.matchWidth());
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("重命名对话").setView(box)
                .setPositiveButton("保存", null).setNegativeButton("取消", null).create();
        dialog.setOnShowListener(ignored -> {
            field.requestFocus();
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String title = field.getText().toString().trim();
                if (title.isEmpty()) { field.setError("请输入标题"); return; }
                conversation.title = title;
                saveChatsAsync();
                rebuildDrawer();
                dialog.dismiss();
            });
        });
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        dialog.show();
    }

    private void confirmDeleteConversation(final Models.Conversation conv) {
        new AlertDialog.Builder(this)
                .setTitle("删除对话？")
                .setMessage("“" + conv.title + "”将从本机永久删除。")
                .setPositiveButton("删除", (d, w) -> {
                    Runnable del = () -> {
                        drafts.forget(modelsAccountKey, conv);
                        prefs.edit().remove("pinned_" + conv.id).apply();
                        conversations.remove(conv);
                        photoStrip.forget(modelsAccountKey,conv);
                        if (currentConversation == conv) currentConversation = null;
                        saveChatsAsync();
                        rebuildDrawer();
                        rebuildChat();
                        updateComposer();
                    };
                    if (coordinator.isStreaming() && coordinator.getActiveConversation() == conv) {
                        stopThen(del);
                    } else {
                        del.run();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void saveChatsAsync() {
        final String json = ChatStore.serialize(conversations);
        if (diskExecutor.isShutdown()) return;
        diskExecutor.execute(() -> chatStore.saveJson(json));
    }

    // ---------------------------------------------------------------------
    // Models
    // ---------------------------------------------------------------------

    private void refreshModels() {
        final Models.Account active = auth.getActiveAccount();
        if (active == null || !active.hasTokens() || !active.planEnabled()) return;
        final String accountKey = active.key;
        final int seq = ++modelLoadSeq;
        loadingModels = true;
        updateModelChip();
        updateComposer();
        networkExecutor.execute(() -> {
            try {
                Models.Account acct = auth.getActiveAccount();
                if (acct == null || !acct.key.equals(accountKey)) return;
                acct = auth.refreshIfNeeded(acct, false);
                if (!acct.planEnabled()) {
                    throw new AuthException("会员额度权限已失效，请重新授权", "plan_scope_missing", false);
                }
                List<Models.ModelInfo> list;
                try {
                    list = api.listModels(acct.accessToken, accountKey);
                } catch (ApiException e) {
                    if (e.beforeStream && e.httpStatus == 401) {
                        acct = auth.refreshIfNeeded(acct, true);
                        list = api.listModels(acct.accessToken, accountKey);
                    } else {
                        throw e;
                    }
                }
                final List<Models.ModelInfo> loaded = list;
                final String finalAccountKey = acct.key;
                mainHandler.post(() -> {
                    if (seq != modelLoadSeq) return;
                    Models.Account cur = auth.getActiveAccount();
                    if (cur == null || !cur.key.equals(finalAccountKey)) return;
                    loadingModels = false;
                    models.clear();
                    models.addAll(loaded);
                    String savedSlug = prefs.getString("model_" + accountKey, "");
                    selectedModel = null;
                    for (Models.ModelInfo m : models) {
                        if (m.slug.equals(savedSlug)) {
                            selectedModel = m;
                            break;
                        }
                    }
                    if (selectedModel == null && !models.isEmpty()) selectedModel = models.get(0);
                    updateModelChip();
                    updateComposer();
                });
            } catch (AuthException e) {
                mainHandler.post(() -> {
                    if (seq != modelLoadSeq) return;
                    loadingModels = false;
                    updateModelChip();
                    updateComposer();
                    if (e.reauthRequired) {
                        handleReauthRequired();
                    } else if ("plan_scope_missing".equals(e.code)) {
                        renderMainState();
                    } else {
                        Toast.makeText(MainActivity.this, "模型列表加载失败：" + e.getMessage(),
                                Toast.LENGTH_LONG).show();
                    }
                });
            } catch (ApiException e) {
                mainHandler.post(() -> {
                    if (seq != modelLoadSeq) return;
                    loadingModels = false;
                    updateModelChip();
                    updateComposer();
                    Toast.makeText(MainActivity.this, "模型列表加载失败：" + e.getMessage(),
                            Toast.LENGTH_LONG).show();
                });
            } catch (RuntimeException e) {
                mainHandler.post(() -> {
                    if (seq != modelLoadSeq) return;
                    loadingModels = false;
                    updateModelChip();
                    updateComposer();
                    Toast.makeText(MainActivity.this, "模型列表加载失败，请重试", Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void showModelDialog() {
        if (loadingModels) {
            Toast.makeText(this, "正在加载模型列表…", Toast.LENGTH_SHORT).show();
            return;
        }
        if (models.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("选择模型")
                    .setMessage("暂无可用模型。请刷新当前账号的模型列表。")
                    .setPositiveButton("刷新", (d, w) -> refreshModels())
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        String[] names = new String[models.size()];
        int checked = 0;
        for (int i = 0; i < models.size(); i++) {
            names[i] = models.get(i).displayName;
            if (selectedModel != null && models.get(i).slug.equals(selectedModel.slug)) checked = i;
        }
        new AlertDialog.Builder(this)
                .setTitle("选择模型")
                .setSingleChoiceItems(names, checked, (d, which) -> {
                    d.dismiss();
                    selectModel(models.get(which));
                })
                .setNeutralButton("刷新", (d, w) -> refreshModels())
                .setNegativeButton("取消", null)
                .show();
    }

    private void selectModel(Models.ModelInfo model) {
        selectedModel = model;
        Models.Account active = auth.getActiveAccount();
        if (active != null) {
            prefs.edit().putString("model_" + active.key, model.slug).apply();
        }
        updateModelChip();
        updateComposer();
    }

    // ---------------------------------------------------------------------
    // Authentication
    // ---------------------------------------------------------------------

    private void startSignIn(final Models.Account account, final boolean forceConsent) {
        if (signingIn) return;
        stopThen(() -> startSignInNow(account, forceConsent));
    }

    private void startSignInNow(final Models.Account account, final boolean forceConsent) {
        if (signingIn) return;
        if (usageWindow!=null) usageWindow.close();
        signingIn = true;
        final long gen = ++authGeneration;
        closeDrawer();
        showProgress("正在准备安全登录…", true);
        networkExecutor.execute(() -> {
            try {
                final AuthManager.AuthAttempt attempt = auth.createAttempt(account, forceConsent);
                mainHandler.post(() -> {
                    if (!signingIn || gen != authGeneration) {
                        auth.cancelAttempt(attempt);
                        return;
                    }
                    currentAttempt = attempt;
                    r.progressText.setText("正在等待 ChatGPT 授权…");
                    try {
                        startForegroundService(new Intent(this, LoginService.class));
                        loginWindow = new LoginWindow(this, this::cancelSignIn, message -> {
                            if (gen != authGeneration || !signingIn) return;
                            cancelSignIn();
                            showAuthErrorDialog(account, forceConsent, new AuthException(message, "login_window"));
                        });
                        loginWindow.show(attempt);
                    } catch (RuntimeException | LinkageError e) {
                        cancelSignIn();
                        showMessageDialog("登录窗口未打开", "请更新 Android System WebView 后重试。");
                        return;
                    }
                    networkExecutor.execute(() -> {
                        try {
                            Models.AuthResult result = auth.completeAttempt(attempt);
                            mainHandler.post(() -> onAuthSuccess(gen, result));
                        } catch (AuthException e) {
                            mainHandler.post(() -> onAuthError(gen, account, forceConsent, e));
                        } catch (RuntimeException e) {
                            mainHandler.post(() -> onAuthError(gen, account, forceConsent,
                                    new AuthException("登录过程发生未预期错误，请重试", "unexpected_error")));
                        }
                    });
                });
            } catch (AuthException e) {
                mainHandler.post(() -> {
                    if (gen != authGeneration) return;
                    signingIn = false;
                    hideProgress();
                    showAuthErrorDialog(account, forceConsent, e);
                });
            }
        });
    }

    private void closeLoginWindow() {
        LoginWindow window = loginWindow;
        loginWindow = null;
        if (window != null) window.close();
        stopService(new Intent(this, LoginService.class));
    }

    private void onAuthSuccess(long gen, Models.AuthResult result) {
        if (gen != authGeneration || !signingIn) return;
        closeLoginWindow();
        signingIn = false;
        currentAttempt = null;
        hideProgress();
        usagePaused = false;
        modelsAccountKey = "";
        models.clear();
        selectedModel = null;
        loadingModels = false;
        modelLoadSeq++;
        currentConversation = null;
        renderMainState();
        if (result.planEnabled && !prefs.getBoolean("welcome_" + result.account.key, false)) {
            prefs.edit().putBoolean("welcome_" + result.account.key, true).apply();
            showWelcomeDialog();
        }
    }

    private void onAuthError(long gen, final Models.Account account, final boolean forceConsent,
                             AuthException e) {
        if (gen != authGeneration || !signingIn) return;
        closeLoginWindow();
        signingIn = false;
        currentAttempt = null;
        hideProgress();
        if ("canceled".equals(e.code)) return;
        showAuthErrorDialog(account, forceConsent, e);
    }

    private void showAuthErrorDialog(final Models.Account account, final boolean forceConsent,
                                     AuthException e) {
        String title = "登录未完成";
        String message = e.getMessage() == null || e.getMessage().isEmpty()
                ? "请重试。" : e.getMessage();
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("重试", (d, w) -> startSignIn(account, forceConsent))
                .setNegativeButton("关闭", null)
                .show();
    }

    private void cancelSignIn() {
        if (!signingIn) return;
        signingIn = false;
        authGeneration++;
        closeLoginWindow();
        AuthManager.AuthAttempt attempt = currentAttempt;
        currentAttempt = null;
        if (attempt != null) auth.cancelAttempt(attempt);
        hideProgress();
    }

    private void showProgress(String text, boolean cancellable) {
        r.progressText.setText(text);
        r.progressCancel.setVisibility(cancellable ? View.VISIBLE : View.GONE);
        r.progressOverlay.setVisibility(View.VISIBLE);
    }

    private void hideProgress() {
        r.progressOverlay.setVisibility(View.GONE);
    }

    private void showWelcomeDialog() {
        new AlertDialog.Builder(this)
                .setTitle("已登录")
                .setMessage("对话将使用你的 ChatGPT 会员额度。")
                .setPositiveButton("知道了", null)
                .setNeutralButton("查看用量", (d, w) -> showUsage())
                .show();
    }

    private void handleReauthRequired() {
        usagePaused = false;
        models.clear();
        selectedModel = null;
        loadingModels = false;
        modelLoadSeq++;
        modelsAccountKey = "";
        currentConversation = null;
        renderMainState();
        final Models.Account active = auth.getActiveAccount();
        new AlertDialog.Builder(this)
                .setTitle("需要重新登录")
                .setMessage("ChatGPT 登录已失效，本地令牌已清除。请重新登录以继续使用会员额度。")
                .setPositiveButton("重新登录", (d, w) -> startSignIn(active, false))
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------------------------------------------------------------------
    // Accounts / sign out
    // ---------------------------------------------------------------------

    private void showAccountDialog() {
        final List<Models.Account> accounts = sortedAccounts();
        final Models.Account active = auth.getActiveAccount();
        final AlertDialog[] dialogRef = new AlertDialog[1];
        final Runnable dismiss = () -> {
            if (dialogRef[0] != null && dialogRef[0].isShowing()) dialogRef[0].dismiss();
        };

        ScrollView scroll = new ScrollView(this);
        LinearLayout box = Ui.column(this);
        box.setPadding(Ui.dp(this, 20), Ui.dp(this, 8), Ui.dp(this, 20), Ui.dp(this, 8));

        if (accounts.isEmpty()) {
            TextView empty = Ui.text(this, "还没有保存的 ChatGPT 账号。", 13.5f, Ui.TEXT_SECONDARY, false);
            box.addView(empty);
        }
        for (final Models.Account a : accounts) {
            boolean isActive = active != null && active.key.equals(a.key);
            LinearLayout row = Ui.row(this);
            AccountPortrait avatar = new AccountPortrait(this);
            avatar.bind(a);
            avatar.setOnClickListener(v -> { dismiss.run(); editAvatar(a.key); });
            row.addView(avatar,Ui.lp(dp(38),dp(38)));
            LinearLayout identity = Ui.column(this);
            identity.setPadding(dp(10),0,0,0);
            row.addView(identity,Ui.lp(0,-2,1));
            row.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
            row.setBackground(Ui.rippleRoundStroke(this, Ui.BG, 14, isActive ? Ui.ACCENT : Ui.DIVIDER,
                    isActive ? 1.5f : 1f));
            LinearLayout.LayoutParams rlp = Ui.matchWidth();
            rlp.topMargin = Ui.dp(this, 8);
            row.setLayoutParams(rlp);
            TextView name = Ui.text(this, a.displayLabel(), 14.5f, Ui.TEXT, true);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            identity.addView(name);
            String sub = isActive ? "当前账号" : "";
            if (!a.hasTokens()) sub = "重新登录";
            else if (!a.planEnabled()) sub = "未启用会员额度";
            if (!sub.isEmpty()) identity.addView(Ui.text(this, sub, 12, Ui.TEXT_SECONDARY, false));
            row.setOnClickListener(v -> {
                dismiss.run();
                selectAccount(a);
            });
            box.addView(row);
        }

        TextView add = secondaryButton("添加其他 ChatGPT 账号");
        LinearLayout.LayoutParams alp = Ui.matchWidth();
        alp.topMargin = Ui.dp(this, 14);
        add.setLayoutParams(alp);
        add.setOnClickListener(v -> {
            dismiss.run();
            startSignIn(null, false);
        });
        box.addView(add);

        if (active != null && active.hasTokens()) {
            TextView relogin = secondaryButton("重新登录当前账号");
            LinearLayout.LayoutParams rlp = Ui.matchWidth();
            rlp.topMargin = Ui.dp(this, 8);
            relogin.setLayoutParams(rlp);
            relogin.setOnClickListener(v -> {
                dismiss.run();
                startSignIn(active, false);
            });
            box.addView(relogin);

            if (!active.planEnabled()) {
                TextView enable = primaryButton("启用 ChatGPT 会员额度");
                LinearLayout.LayoutParams elp = Ui.matchWidth();
                elp.topMargin = Ui.dp(this, 8);
                enable.setLayoutParams(elp);
                enable.setOnClickListener(v -> {
                    dismiss.run();
                    startSignIn(active, true);
                });
                box.addView(enable);
            }
        }

        LinearLayout links = Ui.row(this);
        links.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams llp = Ui.matchWidth();
        llp.topMargin = Ui.dp(this, 14);
        TextView usage = linkText("查看用量");
        usage.setOnClickListener(v -> {
            dismiss.run();
            showUsage();
        });
        links.addView(usage);
        if (active != null && active.hasTokens()) {
            links.addView(Ui.text(this, "  ·  ", 12.5f, Ui.TEXT_MUTED, false));
            TextView out = linkText("退出登录");
            out.setTextColor(Ui.ERROR_TEXT);
            out.setOnClickListener(v -> {
                dismiss.run();
                confirmSignOut(active);
            });
            links.addView(out);
        }
        box.addView(links, llp);

        scroll.addView(box);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("ChatGPT 账号")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .create();
        dialogRef[0] = dialog;
        dialog.show();
    }

    private void selectAccount(final Models.Account account) {
        final Models.Account active = auth.getActiveAccount();
        if (account == null) return;
        if (active != null && active.key.equals(account.key) && account.hasTokens()) {
            renderMainState();
            return;
        }
        if (!account.hasTokens()) {
            startSignIn(account, false);
            return;
        }
        stopThen(() -> {
            if (account.key.equals(active == null ? "" : active.key)) {
                renderMainState();
                return;
            }
            networkExecutor.execute(() -> {
                try {
                    auth.setActive(account.key);
                    mainHandler.post(() -> {
                        usagePaused = false;
                        modelsAccountKey = "";
                        models.clear();
                        selectedModel = null;
                        loadingModels = false;
                        modelLoadSeq++;
                        currentConversation = null;
                        renderMainState();
                    });
                } catch (AuthException e) {
                    mainHandler.post(() -> showMessageDialog("切换账号失败", e.getMessage()));
                }
            });
        });
    }

    private void confirmSignOut(final Models.Account account) {
        new AlertDialog.Builder(this)
                .setTitle("退出登录")
                .setMessage("将撤销当前账号的续期会话并清除本机令牌；聊天记录保留在本机。")
                .setPositiveButton("退出登录", (d, w) -> doSignOut(account))
                .setNegativeButton("取消", null)
                .show();
    }

    private void doSignOut(final Models.Account account) {
        stopThen(() -> {
            showProgress("正在退出登录…", false);
            networkExecutor.execute(() -> {
                try {
                    final Models.SignOutResult result = auth.signOut(account);
                    mainHandler.post(() -> {
                        hideProgress();
                        usagePaused = false;
                        models.clear();
                        selectedModel = null;
                        loadingModels = false;
                        modelLoadSeq++;
                        modelsAccountKey = "";
                        currentConversation = null;
                        renderMainState();
                        if (!result.remoteConfirmed) {
                            showMessageDialog("已在本机退出登录",
                                    "本机令牌已清除，但" + result.message
                                            + "。你可以在 ChatGPT 设置中断开该应用。");
                        } else {
                            Toast.makeText(MainActivity.this, "已退出登录", Toast.LENGTH_SHORT).show();
                        }
                    });
                } catch (AuthException e) {
                    mainHandler.post(() -> {
                        hideProgress();
                        showMessageDialog("退出登录失败", e.getMessage());
                    });
                }
            });
        });
    }

    private void showMessageDialog(String title, String message) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message == null || message.isEmpty() ? "请重试。" : message)
                .setPositiveButton("好", null)
                .show();
    }

    private void showUsage() {
        if (isDestroyed() || isFinishing()) return;
        meter.show(this, () -> openUsagePage(false), () -> openUsagePage(true));
    }

    private void openUsagePage(boolean quick) {
        if (isFinishing() || isDestroyed() || signingIn) return;
        if (usageWindow!=null) {
            if (quick || !usageWindow.isQuick()) return;
            usageWindow.close();
        }
        final Models.Account account = auth.getActiveAccount();
        if (account==null || !account.hasTokens() || !account.planEnabled()) return;
        final String key = account.key;
        if (quick && !meter.beginCheck(key)) return;
        try {
            usageWindow = new OfficialUsageWindow(this,quick,new OfficialUsageWindow.Callback() {
                @Override public void state(String text) { if (!isDestroyed()) meter.state(key,text); }
                @Override public void usage(WebUsage data) {
                    Models.Account active=auth.getActiveAccount();
                    if (!isDestroyed() && active!=null && key.equals(active.key)) meter.receive(key,data);
                }
                @Override public void closed() {
                    usageWindow=null;
                    if (!isDestroyed()) meter.finishCheck(key);
                }
            });
            usageWindow.show(networkExecutor);
        } catch (RuntimeException | LinkageError exception) {
            if (usageWindow!=null) usageWindow.close();
            meter.finishCheck(key);
            meter.state(key,"未能打开官网，请检查网络和 WebView。");
            if (!quick) showMessageDialog("用量页无法打开", "请检查网络连接和 Android System WebView。");
        }
    }
}
