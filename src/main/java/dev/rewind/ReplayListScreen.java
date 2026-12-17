package dev.rewind;

import net.minecraft.Util;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

public class ReplayListScreen extends Screen {
    private static final int PER_PAGE = 7;

    private final Screen parent;
    private final List<Path> files = new ArrayList<>();
    private int page;

    public ReplayListScreen(Screen parent) {
        super(Component.literal("Rewind Replays"));
        this.parent = parent;
    }

    private static Path dir() {
        return net.minecraft.client.Minecraft.getInstance().gameDirectory.toPath().resolve("rewind-replays");
    }

    @Override
    protected void init() {
        files.clear();
        try {
            Files.createDirectories(dir());
            try (Stream<Path> s = Files.list(dir())) {
                s.filter(p -> p.getFileName().toString().endsWith(".rewind"))
                        .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                        .forEach(files::add);
            }
        } catch (IOException e) {
            Rewind.LOGGER.error("Rewind: could not list replays", e);
        }

        int maxPage = Math.max(0, (files.size() - 1) / PER_PAGE);
        page = Math.min(page, maxPage);

        int cx = this.width / 2;
        int y = 44;
        for (int i = page * PER_PAGE; i < Math.min(files.size(), (page + 1) * PER_PAGE); i++) {
            Path file = files.get(i);
            String name = file.getFileName().toString().replace(".rewind", "");
            long size = 0;
            try {
                size = Files.size(file);
            } catch (IOException ignored) {
            }
            String label = name + "   (" + String.format("%.1f", size / 1_048_576.0) + " MB)";
            addRenderableWidget(Button.builder(Component.literal(label), b -> ReplayPlayer.start(file))
                    .bounds(cx - 130, y, 260, 20).build());
            y += 24;
        }

        int by = this.height - 52;
        addRenderableWidget(Button.builder(Component.literal("< Prev"), b -> {
            page = Math.max(0, page - 1);
            rebuildWidgets();
        }).bounds(cx - 130, by, 60, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Next >"), b -> {
            page = Math.min(maxPage, page + 1);
            rebuildWidgets();
        }).bounds(cx + 70, by, 60, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Open Folder"), b -> Util.getPlatform().openFile(dir().toFile()))
                .bounds(cx - 64, by, 128, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Done"), b -> onClose())
                .bounds(cx - 100, this.height - 28, 200, 20).build());
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        super.render(g, mouseX, mouseY, partialTick);
        g.drawCenteredString(this.font, this.title, this.width / 2, 12, 0xFFFFFF);
        if (files.isEmpty()) {
            g.drawCenteredString(this.font, "No replays yet. Press the record key (F9) in a world to make one.",
                    this.width / 2, 60, 0xAAAAAA);
        } else {
            String note;
            int color = 0xAAAAAA;
            if (this.minecraft == null || this.minecraft.level == null) {
                note = "Click a replay to watch it. It opens in a built-in flat replay world.";
            } else if (this.minecraft.getSingleplayerServer() == null) {
                note = "Leave the server first, replays are watched from a singleplayer world.";
                color = 0xFF8080;
            } else if (ReplayPlayer.HOST_ID.equals(this.minecraft.getSingleplayerServer()
                    .getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).normalize().getFileName().toString())) {
                note = "Click a replay to watch it.";
            } else {
                note = "Watching a replay leaves this world (friends get disconnected) and brings you back after.";
                color = 0xFFCC66;
            }
            g.drawCenteredString(this.font, note, this.width / 2, 26, color);
        }
    }

    @Override
    public void onClose() {
        this.minecraft.setScreen(parent);
    }
}
