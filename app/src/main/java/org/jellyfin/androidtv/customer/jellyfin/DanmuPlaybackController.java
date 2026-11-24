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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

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

public class DanmuPlaybackController extends PlaybackController {
    private DanmuApi danmuApi;
    private CustomerUserPreferences customerUserPreferences;

    private BaseDanmakuParser mParser;//解析器对象
    private IDanmakuView mDanmakuView;//弹幕view
    private DanmakuContext mDanmakuContext;

    private volatile long mDanmakuStartSeekPosition = -1;
    private float videoSpeed = 1.0f;
    private boolean mDanmaKuShow;

    // 弹幕时间同步：DanmakuTimer.useVideoTime=true 时，弹幕库每帧读取静态 videoTime。
    // 原实现仅在 500ms 的进度循环中写入，导致弹幕每 0.5 秒才推进一次，表现为掉帧/跳动。
    // 这里用 ~16ms 的高频任务从 ExoPlayer 实时位置写入，使弹幕与视频逐帧对齐。
    private static final long DANMAKU_TIME_SYNC_INTERVAL = 16L;
    private boolean danmakuTimeSyncRunning = false;
    private final Runnable danmakuTimeSyncRunnable = new Runnable() {
        @Override
        public void run() {
            if (!danmakuTimeSyncRunning) return;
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
        mDanmaKuShow = customerUserPreferences.isDanmuController();
        this.danmuApi = KoinJavaComponent.get(DanmuApi.class);
        initDanmaku();
        startDanmakuTimeSync();
//        DanmakuTimer.useOrigin = true;
    }

    /**
     * 启动高频弹幕时间同步任务（约 60fps），仅在首次 init 时启动一次。
     */
    private void startDanmakuTimeSync() {
        if (danmakuTimeSyncRunning) return;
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
        new Thread(() -> {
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
        }).start();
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

    protected void danmakuStop() {
        if (mDanmakuView != null && mDanmakuView.isPrepared() && mDanmakuView.isPaused()) {
            mDanmakuView.stop();
        }
    }

    private void initDanmaku() {
        // 设置最大显示行数
        HashMap<Integer, Integer> maxLinesPair = new HashMap<Integer, Integer>();
        maxLinesPair.put(BaseDanmaku.TYPE_SCROLL_RL, customerUserPreferences.getDanmuRows()); // 滚动弹幕最大显示5行
        // 设置是否禁止重叠
        HashMap<Integer, Boolean> overlappingEnablePair = new HashMap<Integer, Boolean>();
        overlappingEnablePair.put(BaseDanmaku.TYPE_SCROLL_RL, true);
        overlappingEnablePair.put(BaseDanmaku.TYPE_FIX_TOP, true);

        DanamakuAdapter danamakuAdapter = new DanamakuAdapter(mDanmakuView);
        mDanmakuContext = DanmakuContext.create();
        mDanmakuContext.setDanmakuStyle(customerUserPreferences.getDanmuStyle(), 3)
                .setDuplicateMergingEnabled(true)
                .setScrollSpeedFactor(customerUserPreferences.getDanmuSpeed())
                .setScaleTextSize(customerUserPreferences.getDanmuFontSize())
                .setCacheStuffer(new SpannedCacheStuffer(), danamakuAdapter) // 图文混排使用SpannedCacheStuffer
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
                        if (danmakuStartSeekPosition > 0) {
                            danmakuView.start();
                            danmakuView.seekTo(danmakuStartSeekPosition);
                        } else {
                            danmakuView.start();
                        }
                        if (videoSpeed != 1.0f) {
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
            InvalidStatusException invalidStatusException = null;
            if (e instanceof InvalidStatusException) {
                invalidStatusException = (InvalidStatusException) e;
            } else if (e.getCause() instanceof InvalidStatusException) {
                invalidStatusException = (InvalidStatusException) e.getCause();
            }
            if (invalidStatusException != null) {
                int status = invalidStatusException.getStatus();
                if (status >= 400 && status < 500) {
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

    public boolean isShowDanmu() {
        return mDanmaKuShow;
    }

    public void changeDanmuShow(boolean show) {
        this.mDanmaKuShow = show;
        resolveDanmakuShow();
    }

    /**
     * 弹幕的显示与关闭
     */
    private void resolveDanmakuShow() {
        mHandler.post(() -> {
            if (mDanmaKuShow) {
                onPrepareDanmaku(DanmuPlaybackController.this, getCurrentlyPlayingItem());
                if (!getDanmakuView().isShown())
                    getDanmakuView().show();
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
        if (!mDanmaKuShow) {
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
     * @param stream
     * @return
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
    private void releaseDanmaku(DanmuPlaybackController danmakuJellyfinGSYVideoPlayer) {
        if (danmakuJellyfinGSYVideoPlayer != null && danmakuJellyfinGSYVideoPlayer.getDanmakuView() != null) {
            danmakuJellyfinGSYVideoPlayer.getDanmakuView().release();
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

    public void setDanmaKuShow(boolean danmaKuShow) {
        mDanmaKuShow = danmaKuShow;
    }

    public boolean getDanmaKuShow() {
        return mDanmaKuShow;
    }
}
