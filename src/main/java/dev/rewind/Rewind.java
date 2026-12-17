package dev.rewind;

import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.slf4j.Logger;

import java.nio.file.Path;

@Mod(value = Rewind.MODID, dist = Dist.CLIENT)
public class Rewind {
    public static final String MODID = "rewind";
    public static final Logger LOGGER = LogUtils.getLogger();

    public Rewind(IEventBus modBus) {
        modBus.addListener(Keys::register);
        NeoForge.EVENT_BUS.addListener(Rewind::onClientTick);
        NeoForge.EVENT_BUS.addListener(Rewind::onLoggingIn);
        NeoForge.EVENT_BUS.addListener(Rewind::onLoggingOut);
        NeoForge.EVENT_BUS.addListener(Rewind::onPauseScreen);
        NeoForge.EVENT_BUS.addListener(Rewind::onTitleScreen);
        NeoForge.EVENT_BUS.addListener(Rewind::onRenderGui);
    }

    /** Short status line above the hotbar. */
    public static void message(String text) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.displayClientMessage(Component.literal("[Rewind] " + text), true);
        }
        LOGGER.info("[Rewind] {}", text);
    }

    private static void onLoggingIn(ClientPlayerNetworkEvent.LoggingIn event) {
        PipelineHook.install(event.getConnection());
    }

    private static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        Path saved = Recorder.stop();
        if (saved != null) LOGGER.info("[Rewind] Recording saved to {}", saved);
        ReplayPlayer.reset();
    }

    private static void onTitleScreen(ScreenEvent.Init.Post event) {
        if (event.getScreen() instanceof net.minecraft.client.gui.screens.TitleScreen screen) {
            event.addListener(Button.builder(Component.literal("Replays"),
                            b -> Minecraft.getInstance().setScreen(new ReplayListScreen(screen)))
                    .bounds(6, 6, 80, 20).build());
        }
    }

    private static void onPauseScreen(ScreenEvent.Init.Post event) {
        if (event.getScreen() instanceof PauseScreen screen) {
            if (ReplayPlayer.isActive()) {
                event.addListener(Button.builder(Component.literal("Exit Replay"),
                                b -> ReplayPlayer.exit())
                        .bounds(6, 6, 100, 20).build());
            } else {
                event.addListener(Button.builder(Component.literal("Replays"),
                                b -> Minecraft.getInstance().setScreen(new ReplayListScreen(screen)))
                        .bounds(6, 6, 80, 20).build());
            }
        }
    }

    private static void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();

        // keybinds
        while (Keys.RECORD.consumeClick()) {
            if (Recorder.current() != null) {
                Path saved = Recorder.stop();
                message("Recording saved: " + (saved == null ? "?" : saved.getFileName()));
            } else {
                String error = Recorder.start();
                message(error == null ? "Recording started." : error);
            }
        }
        while (Keys.MENU.consumeClick()) {
            if (mc.screen == null) mc.setScreen(new ReplayListScreen(null));
        }
        ReplayPlayer replay = ReplayPlayer.current();
        if (replay != null) {
            while (Keys.PAUSE.consumeClick()) replay.togglePause();
            while (Keys.BACK.consumeClick()) replay.skip(net.minecraft.client.gui.screens.Screen.hasShiftDown() ? -600 : -100);
            while (Keys.FORWARD.consumeClick()) replay.skip(net.minecraft.client.gui.screens.Screen.hasShiftDown() ? 600 : 100);
            while (Keys.SLOWER.consumeClick()) replay.changeSpeed(false);
            while (Keys.FASTER.consumeClick()) replay.changeSpeed(true);
            while (Keys.EXIT.consumeClick()) {
                ReplayPlayer.exit();
                return;
            }
        }

        ReplayPlayer.tickPending();

        if (mc.isPaused()) return;

        Recorder recorder = Recorder.current();
        if (recorder != null) recorder.onClientTick();
        if (ReplayPlayer.current() != null) ReplayPlayer.current().tick();
    }

    private static void onRenderGui(RenderGuiEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.options.hideGui) return;
        GuiGraphics g = event.getGuiGraphics();

        Recorder recorder = Recorder.current();
        if (recorder != null && (System.currentTimeMillis() / 500) % 2 == 0) {
            g.drawString(mc.font, "● REC " + time(recorder.ticks()), 6, 6, 0xFFFF4040, true);
        }

        ReplayPlayer replay = ReplayPlayer.current();
        if (replay != null) {
            int w = g.guiWidth();
            int barW = 240;
            int x = (w - barW) / 2;
            int y = 8;
            g.fill(x, y, x + barW, y + 6, 0x90000000);
            float frac = replay.length() == 0 ? 0 : (float) replay.position() / replay.length();
            g.fill(x, y, x + (int) (barW * frac), y + 6, 0xFF55FF55);
            String text = time(replay.position()) + " / " + time(replay.length())
                    + "   x" + trim(replay.speed()) + (replay.paused() ? "   [PAUSED]" : "");
            g.drawCenteredString(mc.font, text, w / 2, y + 10, 0xFFFFFF);
            g.drawCenteredString(mc.font, "K pause   J/L skip (Shift = more)   , . speed   O exit", w / 2, y + 22, 0xAAAAAA);
        }
    }

    private static String time(int ticks) {
        int s = ticks / 20;
        return String.format("%02d:%02d", s / 60, s % 60);
    }

    private static String trim(float f) {
        return f == (int) f ? String.valueOf((int) f) : String.valueOf(f);
    }
}
