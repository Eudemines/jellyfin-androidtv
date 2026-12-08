package org.jellyfin.androidtv.customer.jellyfin;

import android.content.Context;
import android.text.TextUtils;

import androidx.annotation.NonNull;

import org.jellyfin.androidtv.BuildConfig;
import org.jellyfin.androidtv.customer.CustomerUserPreferences;
import org.jellyfin.androidtv.customer.common.CustomerCommonUtils;
import org.jellyfin.androidtv.customer.danmu.BiliDanmukuParser;
import org.jellyfin.androidtv.customer.danmu.DanamakuAdapter;
import org.jellyfin.androidtv.danmu.api.DanmuApi;
import org.jellyfin.androidtv.data.compat.StreamInfo;
import org.jellyfin.androidtv.ui.playback.CustomPlaybackOverlayFragment;
import org.jellyfin.androidtv.ui.playback.PlaybackController;
import org.jellyfin.androidtv.ui.playback.VideoManager;
import org.jellyfin.sdk.api.client.Response;
import org.jellyfin.sdk.api.client.exception.InvalidStatusException;
import org.jellyfin.sdk.model.api.BaseItemDto;
import org.koin.java.KoinJavaComponent;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import master.flame.danmaku.controller.IDanmakuView;
import master.flame.danmaku.danmaku.loader.ILoader;
import master.flame.danmaku.danmaku.loader.IllegalDataException;
import master.flame.danmaku.danmaku.loader.android.DanmakuLoaderFactory;
import master.flame.danmaku.danmaku.model.BaseDanmaku;
import master.flame.danmaku.danmaku.model.DanmakuTimer;
import master.flame.danmaku.danmaku.model.android.DanmakuContext;
import master.flame.danmaku.danmaku.model.android.Danmakus;
import master.flame.danmaku.danmaku.model.android.SpannedCacheStuffer;
import master.flame.danmaku.danmaku.parser.BaseDanmakuParser;
import master.flame.danmaku.danmaku.parser.IDataSource;
import timber.log.Timber;

/**
 * 弹幕播放控制器，在 {@link PlaybackController} 基础上叠加弹幕加载、解析、同步与显示控制。
 *
 * @author fengymi
 */
public class DanmuPlaybackController extends PlaybackController {
    /** 默认播放速率，等于该值时无需向弹幕引擎单独设置 */
    private static final float DEFAULT_VIDEO_SPEED = 1.0f;
    /** 弹幕引擎最大显示行数上限 */
    private static final int DANMAKU_MAX_LINES = 3;
    /** HashMap 初始容量：滚动与顶部两类弹幕 */
    private static final int DANMAKU_MAP_INITIAL_CAPACITY = 4;

    private DanmuApi danmuApi;
    private CustomerUserPreferences customerUserPreferences;

    /** 解析器对象 */
    private BaseDanmakuParser mParser;
    /** 弹幕 view */
    private IDanmakuView mDanmakuView;
    private DanmakuContext mDanmakuContext;

    private volatile long mDanmakuStartSeekPosition = -1;
    private float videoSpeed = DEFAULT_VIDEO_SPEED;
    private boolean mDanmakuShow;

    /**
     * 弹幕时间同步间隔（毫秒）。DanmakuTimer.useVideoTime=true 时弹幕库每帧读取静态 videoTime，
     * 原实现仅在 500ms 的进度循环中写入，导致弹幕每 0.5 秒才推进一次，表现为掉帧/跳动；
     * 这里用 ~16ms 的高频任务从 ExoPlayer 实时位置写入，使弹幕与视频逐帧对齐。
     */
    private static final long DANMAKU_TIME_SYNC_INTERVAL = 16L;
    /**
     * 弹幕加载单线程池，避免每次切换剧集都显式创建线程。
     * 显式使用 ThreadPoolExecutor 构造，明确核心/最大线程数与队列，规避 Executors 工厂的资源耗尽风险。
     */
    private static final ExecutorService DANMAKU_LOAD_EXECUTOR = new ThreadPoolExecutor(
            1, 1,
            0L, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(),
            new ThreadPoolExecutor.CallerRunsPolicy());
    private boolean danmakuTimeSyncRunning = false;
    private final Runnable danmakuTimeSyncRunnable = new Runnable() {
        @Override
        public void run() {
            if (!danmakuTimeSyncRunning) {
                return;
            }
            // fragment 已销毁（退出播放器）则自停，避免 Handler 持有引用造成泄漏
            if (!hasFragment()) {
                stopDanmakuTimeSync();
                return;
            }
            try {
                if (hasInitializedVideoManager() && isPlaying() && mDanmakuView != null && mDanmakuView.isPrepared()) {
                    DanmakuTimer.videoTime = mVideoManager.getCurrentPosition();
                }
            } finally {
                if (danmakuTimeSyncRunning) {
                    mHandler.postDelayed(this, DANMAKU_TIME_SYNC_INTERVAL);
                }
            }
        }
    };

    private BaseItemDto danmuItem;

    public DanmuPlaybackController(List<BaseItemDto> items, CustomPlaybackOverlayFragment fragment) {
        super(items, fragment);
    }

    public DanmuPlaybackController(List<BaseItemDto> items, CustomPlaybackOverlayFragment fragment, int startIndex) {
        super(items, fragment, startIndex);
        customerUserPreferences = KoinJavaComponent.get(CustomerUserPreferences.class);
    }

    @Override
    public void init(@NonNull VideoManager mgr, @NonNull CustomPlaybackOverlayFragment fragment) {
        super.init(mgr, fragment);
        mDanmakuView = fragment.binding.danmuView;
        mDanmakuView.showFPS(customerUserPreferences.isDanmuFps());
        mDanmakuShow = customerUserPreferences.isDanmuController();
        this.danmuApi = KoinJavaComponent.get(DanmuApi.class);
        initDanmaku();
        startDanmakuTimeSync();
    }

    /**
     * 启动高频弹幕时间同步任务（约 60fps），仅在首次 init 时启动一次。
     */
    private void startDanmakuTimeSync() {
        if (danmakuTimeSyncRunning) {
            return;
        }
        danmakuTimeSyncRunning = true;
        mHandler.post(danmakuTimeSyncRunnable);
    }

    /**
     * 停止高频弹幕时间同步任务，播放结束/出错时调用，避免后台空转。
     */
    private void stopDanmakuTimeSync() {
        danmakuTimeSyncRunning = false;
        mHandler.removeCallbacks(danmakuTimeSyncRunnable);
    }

    @Override
    protected void doStartItem(BaseItemDto item, long position, StreamInfo response) {
        DANMAKU_LOAD_EXECUTOR.execute(() -> {
            IDanmakuView danmakuView = getDanmakuView();
            if (danmakuView.isPrepared()) {
                danmakuView.stop();
            }

            if (position > 0) {
                setDanmakuStartSeekPosition(position);
            } else {
                setDanmakuStartSeekPosition(-1);
            }
            onPrepareDanmaku(DanmuPlaybackController.this, item);
        });
    }

    @Override
    public void pause() {
        super.pause();
        danmakuOnPause();
    }

    @Override
    public void play(long position) {
        boolean resume = mPlaybackState == PlaybackState.PAUSED;
        super.play(position);
        if (resume) {
            resume();
        }
    }

    public void resume() {
        danmakuOnResume();
    }

    @Override
    public void stop() {
        super.stop();
        releaseDanmaku(this);
    }

    @Override
    public void onCompletion() {
        super.onCompletion();
        releaseDanmaku(this);
    }

    @Override
    public void playerErrorEncountered() {
        super.playerErrorEncountered();
        releaseDanmaku(this);
    }

    @Override
    public void seek(long pos, boolean skipToNext) {
        super.seek(pos, skipToNext);
        // 下一集不进行
        if (getDanmakuView() == null || !getDanmakuView().isPrepared()) {
            //如果没有初始化过的，记录位置等待
            setDanmakuStartSeekPosition(pos);
        } else {
            //如果已经初始化过的，直接seek到对于位置
            resolveDanmakuSeek(this, pos);
        }
    }

    protected void danmakuOnPause() {
        if (mDanmakuView != null && mDanmakuView.isPrepared()) {
            mDanmakuView.pause();
        }
    }

    protected void danmakuOnResume() {
        if (mDanmakuView != null && mDanmakuView.isPrepared() && mDanmakuView.isPaused()) {
            mDanmakuView.resume();
        }
    }

    private void initDanmaku() {
        // 设置最大显示行数
        HashMap<Integer, Integer> maxLinesPair = new HashMap<>(DANMAKU_MAP_INITIAL_CAPACITY);
        // 滚动弹幕按用户设置的最大行数显示
        maxLinesPair.put(BaseDanmaku.TYPE_SCROLL_RL, customerUserPreferences.getDanmuRows());
        // 设置是否禁止重叠
        HashMap<Integer, Boolean> overlappingEnablePair = new HashMap<>(DANMAKU_MAP_INITIAL_CAPACITY);
        overlappingEnablePair.put(BaseDanmaku.TYPE_SCROLL_RL, true);
        overlappingEnablePair.put(BaseDanmaku.TYPE_FIX_TOP, true);

        DanamakuAdapter danamakuAdapter = new DanamakuAdapter(mDanmakuView);
        mDanmakuContext = DanmakuContext.create();
        mDanmakuContext.setDanmakuStyle(customerUserPreferences.getDanmuStyle(), DANMAKU_MAX_LINES)
                .setDuplicateMergingEnabled(true)
                .setScrollSpeedFactor(customerUserPreferences.getDanmuSpeed())
                .setScaleTextSize(customerUserPreferences.getDanmuFontSize())
                // 图文混排使用 SpannedCacheStuffer
                .setCacheStuffer(new SpannedCacheStuffer(), danamakuAdapter)
                .setMaximumLines(maxLinesPair)
                .preventOverlapping(overlappingEnablePair);

        DanmakuTimer.debug = BuildConfig.DEBUG;
        DanmakuTimer.useVideoTime = true;
        if (mDanmakuView != null) {
            mDanmakuView.setCallback(new master.flame.danmaku.controller.DrawHandler.Callback() {
                @Override
                public void updateTimer(DanmakuTimer timer) {
                }

                @Override
                public void drawingFinished() {

                }

                @Override
                public void danmakuShown(BaseDanmaku danmaku) {
                }

                @Override
                public void prepared() {
                    IDanmakuView danmakuView = getDanmakuView();
                    if (danmakuView != null) {
                        long danmakuStartSeekPosition = Math.max(getDanmakuStartSeekPosition(), mCurrentPosition);
                        danmakuView.start();
                        if (danmakuStartSeekPosition > 0) {
                            danmakuView.seekTo(danmakuStartSeekPosition);
                        }
                        if (Float.compare(videoSpeed, DEFAULT_VIDEO_SPEED) != 0) {
                            danmakuView.setVideoSpeed(videoSpeed);
                        }
                        resolveDanmakuShow();
                    }
                }
            });
            mDanmakuView.enableDanmakuDrawingCache(false);
        }
    }

    private InputStream getIsStream() {
        BaseItemDto currentlyPlayingItem = getCurrentlyPlayingItem();
        if (currentlyPlayingItem == null) {
            return null;
        }

        Response<byte[]> danmuXmlFileById = null;
        try {
            danmuXmlFileById = danmuApi.getDanmuXmlFileById(currentlyPlayingItem.getId(), new HashSet<>());
        } catch (Exception e) {
            Context context = mFragment == null ? null : mFragment.getContext();
            InvalidStatusException invalidStatusException = findInvalidStatusException(e);
            if (invalidStatusException != null) {
                int status = invalidStatusException.getStatus();
                if (status >= HttpURLConnection.HTTP_BAD_REQUEST && status < HttpURLConnection.HTTP_INTERNAL_ERROR) {
                    CustomerCommonUtils.show(context, "该视频没有弹幕");
                }
            } else {
                // 部分异常（如无 message 的网络/解析错误）getMessage() 为 null，
                // 直接拼接会显示 "获取弹幕失败:null"，这里做兜底。
                String errorDetail = e.getMessage();
                CustomerCommonUtils.show(context,
                        TextUtils.isEmpty(errorDetail) ? "获取弹幕失败" : "获取弹幕失败：" + errorDetail);
            }
            Timber.e(e, "获取弹幕失败");
        }

        if (danmuXmlFileById == null || danmuXmlFileById.getContent() == null) {
            // 服务端返回空内容时不要构造 ByteArrayInputStream(null)（会 NPE），
            // 视作该视频暂无弹幕，静默返回空流由上层创建空解析器。
            Timber.i("该视频暂无弹幕内容");
            return null;
        }

        danmuItem = currentlyPlayingItem;
        return new ByteArrayInputStream(danmuXmlFileById.getContent());
    }

    /**
     * 从异常链中找出 SDK 的状态码异常。Kotlin 侧不声明受检异常，
     * 故以 Throwable 为入参以便运行时动态判断（避免编译期"恒为 false"的误报）。
     *
     * @param throwable 捕获到的异常
     * @return 异常链中的状态码异常，未找到时返回 null
     */
    private static InvalidStatusException findInvalidStatusException(Throwable throwable) {
        if (throwable instanceof InvalidStatusException) {
            return (InvalidStatusException) throwable;
        }
        Throwable cause = throwable.getCause();
        if (cause instanceof InvalidStatusException) {
            return (InvalidStatusException) cause;
        }
        return null;
    }

    public boolean isShowDanmu() {
        return mDanmakuShow;
    }

    public void changeDanmuShow(boolean show) {
        this.mDanmakuShow = show;
        resolveDanmakuShow();
    }

    /**
     * 弹幕的显示与关闭
     */
    private void resolveDanmakuShow() {
        mHandler.post(() -> {
            if (mDanmakuShow) {
                onPrepareDanmaku(DanmuPlaybackController.this, getCurrentlyPlayingItem());
                if (!getDanmakuView().isShown()) {
                    getDanmakuView().show();
                }
            } else {
                if (getDanmakuView().isShown()) {
                    getDanmakuView().hide();
                }
            }
        });
    }

    /**
     * 开始播放弹幕
     */
    private void onPrepareDanmaku(DanmuPlaybackController gsyVideoPlayer, BaseItemDto item) {
        if (!mDanmakuShow) {
            // 未开启不加载
            return;
        }

        IDanmakuView danmakuView = gsyVideoPlayer.getDanmakuView();
        if (danmakuView != null && !danmakuView.isPrepared() && gsyVideoPlayer.getParser() != null) {
            danmakuView.prepare(gsyVideoPlayer.getParser(),
                    gsyVideoPlayer.getDanmakuContext());
        }

        if (danmakuView != null) {
            // 设置时间偏移
            danmakuView.setOffsetTime(customerUserPreferences.getSeasonDanmuOffset(item));
        }
    }

    /**
     * 弹幕偏移
     */
    private void resolveDanmakuSeek(DanmuPlaybackController gsyVideoPlayer, long time) {
        if (gsyVideoPlayer.getDanmakuView() != null && gsyVideoPlayer.getDanmakuView().isPrepared()) {
            gsyVideoPlayer.getDanmakuView().seekTo(time);
        }
    }

    /**
     * 创建解析器对象，解析输入流
     *
     * @param stream 弹幕 XML 输入流，为 null 时返回空解析器
     * @return 解析后的弹幕解析器
     */
    private BaseDanmakuParser createParser(InputStream stream) {

        if (stream == null) {
            return new BaseDanmakuParser() {

                @Override
                protected Danmakus parse() {
                    return new Danmakus();
                }
            };
        }

        ILoader loader = DanmakuLoaderFactory.create(DanmakuLoaderFactory.TAG_BILI);

        try {
            loader.load(stream);
        } catch (IllegalDataException e) {
            e.printStackTrace();
        }
        BaseDanmakuParser parser = new BiliDanmukuParser();
        IDataSource<?> dataSource = loader.getDataSource();
        parser.load(dataSource);
        return parser;

    }

    /**
     * 释放弹幕控件
     */
    private void releaseDanmaku(DanmuPlaybackController controller) {
        if (controller != null && controller.getDanmakuView() != null) {
            controller.getDanmakuView().release();
        }
    }

    public BaseDanmakuParser getParser() {
        BaseItemDto currentlyPlayingItem = getCurrentlyPlayingItem();
        if (mParser == null || currentlyPlayingItem != danmuItem) {
            mParser = createParser(getIsStream());
        }
        return mParser;
    }

    public DanmakuContext getDanmakuContext() {
        return mDanmakuContext;
    }

    @Override
    public void setPlaybackSpeed(float speed) {
        super.setPlaybackSpeed(speed);
        videoSpeed = speed;
        IDanmakuView danmakuView = getDanmakuView();
        if (danmakuView != null) {
            danmakuView.setVideoSpeed(videoSpeed);
        }
    }

    @Override
    protected void refreshCurrentPosition() {
        super.refreshCurrentPosition();
        // 高频同步任务在播放时会逐帧写入 videoTime；这里仅在任务未运行（如播放未开始）
        // 时用低频位置兜底，避免 500ms 的旧值周期性覆盖高频值造成弹幕回跳。
        if (!danmakuTimeSyncRunning || !isPlaying()) {
            DanmakuTimer.videoTime = mCurrentPosition;
        }
    }

    public IDanmakuView getDanmakuView() {
        return mDanmakuView;
    }

    public long getDanmakuStartSeekPosition() {
        return mDanmakuStartSeekPosition;
    }

    public void setDanmakuStartSeekPosition(long danmakuStartSeekPosition) {
        this.mDanmakuStartSeekPosition = danmakuStartSeekPosition;
    }

}
