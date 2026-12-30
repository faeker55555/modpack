package dev.faekpack.companion;

import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineEditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

public final class IssueCatcherScreen extends Screen {
    private static final List<String> COMPONENTS = List.of(
        "mods/neoforge_pt (TexelRT)",
        "mods/bootstrapper",
        "mods/winter_workshop",
        "pack/manifest.json",
        "docs / CI"
    );

    private final Screen parent;
    private final ClientIssueCatcher catcher;
    private Path mediaFile;

    private String selectedComponent = COMPONENTS.get(0);
    private String savedTitle = "[In-Game Bug]: ";
    private String savedNotes = "";
    private boolean includeDiag = true;

    private EditBox titleBox;
    private MultiLineEditBox notesBox;
    private EditBox tokenBox;
    private Checkbox diagCheck;
    private Button pushBtn;
    private Button openIssueBtn;

    private volatile String statusText = "";
    private volatile int statusColor = 0xCCCCCC;
    private volatile boolean pushing = false;
    private volatile String createdUrl = null;

    public IssueCatcherScreen(Screen parent, ClientIssueCatcher catcher, Path mediaFile) {
        super(Component.literal("FaekPack Issue Catcher"));
        this.parent = parent;
        this.catcher = catcher;
        this.mediaFile = mediaFile;
    }

    public void setMediaFile(Path file) {
        this.mediaFile = file;
    }

    @Override
    protected void init() {
        int panelW = Math.min(440, width - 24);
        int left = (width - panelW) / 2;
        int y = 26;

        // Media action row
        int half = (panelW - 6) / 2;
        addRenderableWidget(Button.builder(Component.literal("Take Screenshot"), b -> {
            saveDraft();
            Minecraft.getInstance().setScreen(null);
            catcher.captureAndOpen(null);
        }).bounds(left, y, half, 20).build());

        String recLabel = catcher.capturer().isRecording() ? "Stop MP4 Recording" : "Record MP4 (F12)";
        addRenderableWidget(Button.builder(Component.literal(recLabel), b -> {
            saveDraft();
            if (catcher.capturer().isRecording()) {
                catcher.capturer().stopRecording();
                statusText = "Finalizing MP4...";
                statusColor = 0xFFE080;
            } else {
                Minecraft.getInstance().setScreen(null);
                catcher.toggleRecording();
            }
        }).bounds(left + half + 6, y, half, 20).build());
        y += 38;

        // Component selector
        addRenderableWidget(CycleButton.<String>builder(Component::literal)
            .withValues(COMPONENTS)
            .withInitialValue(selectedComponent)
            .create(left, y, panelW, 20, Component.literal("Component"), (btn, val) -> selectedComponent = val));
        y += 24;

        // Title
        titleBox = new EditBox(font, left, y + 10, panelW, 20, Component.literal("Issue title"));
        titleBox.setMaxLength(160);
        titleBox.setValue(savedTitle);
        addRenderableWidget(titleBox);
        y += 36;

        // Description
        int notesH = Math.max(48, Math.min(84, height - y - 130));
        notesBox = new MultiLineEditBox(font, left, y + 10, panelW, notesH, Component.literal("What happened / steps to reproduce..."), Component.literal("Description"));
        notesBox.setValue(savedNotes);
        addRenderableWidget(notesBox);
        y += notesH + 16;

        // Diagnostics checkbox
        diagCheck = Checkbox.builder(Component.literal("Include coords, TexelRT/GPU info & latest.log tail"), font)
            .pos(left, y)
            .selected(includeDiag)
            .onValueChange((cb, val) -> includeDiag = val)
            .build();
        addRenderableWidget(diagCheck);
        y += 24;

        // Auth row: token input + Save + Detect gh
        int btnW = 72;
        int tokW = panelW - btnW * 2 - 8;
        tokenBox = new EditBox(font, left, y, tokW, 20, Component.literal("GitHub PAT (optional if gh logged in)"));
        tokenBox.setMaxLength(200);
        tokenBox.setHint(Component.literal("GitHub PAT (blank = use gh CLI / saved)"));
        addRenderableWidget(tokenBox);

        addRenderableWidget(Button.builder(Component.literal("Save PAT"), b -> {
            String t = tokenBox.getValue().trim();
            if (t.isEmpty()) {
                statusText = "Paste a GitHub token first.";
                statusColor = 0xFF7070;
                return;
            }
            try {
                IssueCatcherConfig.saveToken(t);
                tokenBox.setValue("");
                statusText = "Token saved privately to .faekpack/github-token";
                statusColor = 0x76E076;
            } catch (Exception e) {
                statusText = "Failed to save token: " + e.getMessage();
                statusColor = 0xFF7070;
            }
        }).bounds(left + tokW + 4, y, btnW, 20).build());

        addRenderableWidget(Button.builder(Component.literal("Check gh"), b -> {
            String src = IssueCatcherConfig.tokenSource();
            if (src != null) {
                statusText = "Auth ready: " + src;
                statusColor = 0x76E076;
            } else {
                statusText = "No token found (run `gh auth login` or paste PAT)";
                statusColor = 0xFF9050;
            }
        }).bounds(left + tokW + btnW + 8, y, btnW, 20).build());
        y += 26;

        // Bottom actions
        int actionW = (panelW - 12) / 3;
        pushBtn = Button.builder(Component.literal("Push to GitHub"), b -> onPush()).bounds(left, y, actionW, 20).build();
        pushBtn.active = !pushing;
        addRenderableWidget(pushBtn);

        openIssueBtn = Button.builder(Component.literal("Open Issue"), b -> {
            if (createdUrl != null && !createdUrl.isBlank()) {
                Util.getPlatform().openUri(createdUrl);
            }
        }).bounds(left + actionW + 6, y, actionW, 20).build();
        openIssueBtn.active = createdUrl != null && !createdUrl.isBlank();
        addRenderableWidget(openIssueBtn);

        addRenderableWidget(Button.builder(Component.literal("Close"), b -> onClose())
            .bounds(left + (actionW + 6) * 2, y, actionW, 20).build());

        if (statusText.isEmpty()) {
            String src = IssueCatcherConfig.tokenSource();
            statusText = src != null ? ("GitHub auth: " + src) : "GitHub auth not configured (local save only until set)";
            statusColor = src != null ? 0x90D890 : 0xFFE080;
        }
    }

    private void saveDraft() {
        if (titleBox != null) savedTitle = titleBox.getValue();
        if (notesBox != null) savedNotes = notesBox.getValue();
    }

    private void onPush() {
        if (pushing) return;
        saveDraft();
        pushing = true;
        pushBtn.active = false;
        statusText = "Uploading to " + catcher.config().repoOwner + "/" + catcher.config().repoName + "...";
        statusColor = 0xFFE080;

        Minecraft mc = Minecraft.getInstance();
        IssueCatcherConfig cfg = catcher.config();
        String typedTok = tokenBox.getValue().trim();
        String token = !typedTok.isEmpty() ? typedTok : IssueCatcherConfig.resolveToken();
        String diag = includeDiag ? GitHubIssueClient.collectDiagnostics(mc, token) : "";
        Path media = this.mediaFile;
        String title = this.savedTitle;
        String comp = this.selectedComponent;
        String notes = this.savedNotes;

        Thread t = new Thread(() -> {
            try {
                GitHubIssueClient client = new GitHubIssueClient();
                GitHubIssueClient.IssueResult res = client.submitIssue(cfg, token, title, comp, notes, media, diag);
                mc.execute(() -> {
                    pushing = false;
                    createdUrl = res.htmlUrl();
                    if (pushBtn != null) pushBtn.active = true;
                    if (openIssueBtn != null) openIssueBtn.active = !createdUrl.isBlank();
                    statusText = "Created issue #" + res.number() + "!";
                    statusColor = 0x76E076;
                    if (mc.player != null) {
                        mc.player.displayClientMessage(
                            Component.literal("[FaekPack] Issue #" + res.number() + " created: ")
                                .append(Component.literal(res.htmlUrl()).setStyle(
                                    Style.EMPTY.withUnderlined(true).withColor(0x66CCFF)
                                        .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, res.htmlUrl())))),
                            false
                        );
                    }
                });
            } catch (Exception e) {
                mc.execute(() -> {
                    pushing = false;
                    if (pushBtn != null) pushBtn.active = true;
                    statusText = "Error: " + e.getMessage();
                    statusColor = 0xFF7070;
                });
            }
        }, "faekpack-issue-push");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        renderBackground(g, mouseX, mouseY, partialTick);
        int panelW = Math.min(440, width - 24);
        int left = (width - panelW) / 2;
        g.fill(left - 8, 8, left + panelW + 8, height - 10, 0xB010141A);
        g.drawCenteredString(font, title, width / 2, 13, 0xFFFFFF);

        // Media badge
        String mediaDesc = "Media: none (press Take Screenshot or Record MP4)";
        int mediaCol = 0xAAAAAA;
        if (mediaFile != null && Files.exists(mediaFile)) {
            try {
                long sz = Files.size(mediaFile);
                String sizeStr = sz >= 1024 * 1024
                    ? String.format(Locale.ROOT, "%.2f MB", sz / (1024.0 * 1024.0))
                    : String.format(Locale.ROOT, "%.0f KB", sz / 1024.0);
                mediaDesc = "Attached: " + mediaFile.getFileName() + " (" + sizeStr + ")";
                mediaCol = 0x80E8FF;
            } catch (Exception ignored) {
            }
        }
        g.drawString(font, mediaDesc, left, 51, mediaCol, true);
        if (titleBox != null) g.drawString(font, "Title", left, titleBox.getY() - 10, 0xCCCCCC, false);
        if (notesBox != null) g.drawString(font, "Description / Repro", left, notesBox.getY() - 10, 0xCCCCCC, false);

        super.render(g, mouseX, mouseY, partialTick);

        if (!statusText.isEmpty()) {
            g.drawWordWrap(font, Component.literal(statusText), left, height - 24, panelW, statusColor);
        }
    }

    @Override
    public void onClose() {
        saveDraft();
        Minecraft.getInstance().setScreen(parent);
    }
}
