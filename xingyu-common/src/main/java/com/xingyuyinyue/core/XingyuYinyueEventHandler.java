package com.xingyuyinyue.core;

import com.xingyuyinyue.core.rendering.texture.Textures;
import com.xingyuyinyue.core.screens.ncm.PlayerWarmup;

import com.google.common.collect.Queues;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListenableFutureTask;
import lombok.Getter;
import org.apache.commons.lang3.Validate;
import com.xingyuyinyue.core.utils.logging.Logger;
import com.xingyuyinyue.api.events.EventRender2D;
import com.xingyuyinyue.api.interfaces.EventHandler;
import com.xingyuyinyue.automix.ui.AutomixTransitionAnimation;
import com.xingyuyinyue.core.rendering.DownloadDynamicIsland;
import com.xingyuyinyue.core.rendering.MusicSpectrumRenderer;
import com.xingyuyinyue.render.skija.SkijaHost;
import com.xingyuyinyue.core.rendering.animation.Interpolations;
import com.xingyuyinyue.core.utils.logging.LogManager;

import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;

/**
 */
public class XingyuYinyueEventHandler implements EventHandler {

    @Getter
    private static final XingyuYinyueEventHandler instance = new XingyuYinyueEventHandler();

    @Getter
    private static final Logger logger = LogManager.getLogger("XingyuYinyueEventHandler");

    private static final long MAIN_TASK_BUDGET_NANOS = 1_000_000L;
    private static final int MAX_MAIN_TASKS_PER_LOOP = 8;
    private final Queue<FutureTask<?>> scheduledTasks = Queues.newArrayDeque();

    @Override
    public void onLoop() {
        DownloadDynamicIsland.maintainMusicCardContext();
        long startedAt = System.nanoTime();
        for (int count = 0; count < MAX_MAIN_TASKS_PER_LOOP; count++) {
            FutureTask<?> task;
            synchronized (this.scheduledTasks) {
                task = this.scheduledTasks.poll();
            }
            if (task == null) break;
            runTask(task, logger);
            if (System.nanoTime() - startedAt >= MAIN_TASK_BUDGET_NANOS) break;
        }
        Textures.processPendingUploads();
        PlayerWarmup.tick(startedAt + MAIN_TASK_BUDGET_NANOS);
    }

    private <V> V runTask(FutureTask<V> task, Logger logger) {
        try {
            task.run();
            return task.get();
        } catch (ExecutionException executionexception) {
            logger.fatal("Error executing task", executionexception);

            if (executionexception.getCause() instanceof OutOfMemoryError) {
                throw (OutOfMemoryError) executionexception.getCause();
            }
        } catch (InterruptedException interruptedexception) {
            logger.fatal("Error executing task", interruptedexception);
        }

        return null;
    }

    public static <V> ListenableFuture<V> addScheduledTask(Callable<V> callableToSchedule) {
        Validate.notNull(callableToSchedule);

        if (!XingyuYinyueExtension.isCallingFromMainThread()) {
            ListenableFutureTask<V> listenablefuturetask = ListenableFutureTask.create(callableToSchedule);

            synchronized (instance.scheduledTasks) {
                instance.scheduledTasks.add(listenablefuturetask);
                return listenablefuturetask;
            }
        } else {
            try {
                return Futures.immediateFuture(callableToSchedule.call());
            } catch (Exception exception) {
                return Futures.immediateFailedFuture(exception);
            }
        }
    }

    public static ListenableFuture<Object> addScheduledTask(Runnable runnableToSchedule) {
        Validate.notNull(runnableToSchedule);
        return instance.addScheduledTask(Executors.callable(runnableToSchedule));
    }

    @Override
    public void onRender2D(EventRender2D event) {
        // The cached host already installed elapsed time for this layer.
        if (!com.xingyuyinyue.render.skija.HudFrameClock.active()) Interpolations.calcFrameDelta();
        com.xingyuyinyue.core.ncm.music.PlaybackPerformance.frame(com.xingyuyinyue.core.ncm.music.CloudMusic.player != null);
        PlayerWarmup.prepareHud();

        MusicSpectrumRenderer.renderHud();
        // The host owns the post-composite callback. Do not enqueue a second, unguarded copy.
        if (DownloadDynamicIsland.hudOverlayDeferred()) return;
        Runnable islandOverlay = () -> {
            DownloadDynamicIsland.renderHudOverlay();
            // 卡点运镜的转场遮罩/黑边不在常规 HUD 路:26.3 的 Hud.extractRenderState
            // 在 isHidden 时跳过 HUD 元素列表,而运镜开着 hideHud —— 遮罩入口被
            // 自己关掉。改走 CineHudMixin(extractRenderState TAIL,闸门之外)。
        };
        if (!com.xingyuyinyue.core.rendering.DownloadDynamicIsland.needsLivePostCompositeBackdrop()
                || !SkijaHost.deferPostCompositeOverlay(islandOverlay)) {
            islandOverlay.run();
        }
    }
}
