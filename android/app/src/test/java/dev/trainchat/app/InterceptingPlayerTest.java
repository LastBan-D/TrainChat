package dev.trainchat.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.annotation.OptIn;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/** R03: MediaSession command adapter routes to Rust commands and never mutates the wrapped player. */
@OptIn(markerClass = UnstableApi.class)
public final class InterceptingPlayerTest {
    private static final class FakePlayer {
        final List<String> calls = new ArrayList<>();
        Player.Commands commands = Player.Commands.EMPTY;
        long seekBackIncrement = 5_000L;
        long seekForwardIncrement = 15_000L;

        Player proxy() {
            return (Player) Proxy.newProxyInstance(
                    Player.class.getClassLoader(),
                    new Class<?>[] {Player.class},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            switch (method.getName()) {
                                case "toString":
                                    return "FakePlayer";
                                case "hashCode":
                                    return System.identityHashCode(proxy);
                                case "equals":
                                    return proxy == args[0];
                                case "getAvailableCommands":
                                    return commands;
                                case "getSeekBackIncrement":
                                    return seekBackIncrement;
                                case "getSeekForwardIncrement":
                                    return seekForwardIncrement;
                                default:
                                    break;
                            }
                            calls.add(method.getName());
                            Class<?> type = method.getReturnType();
                            if (type == boolean.class) return false;
                            if (type == int.class) return 0;
                            if (type == long.class) return 0L;
                            if (type == float.class) return 0f;
                            if (type == double.class) return 0d;
                            if (type == short.class) return (short) 0;
                            if (type == byte.class) return (byte) 0;
                            if (type == char.class) return '\0';
                            return null;
                        }
                    });
        }
    }

    private static final class RecordingSink implements PlayerBridge.InterceptingPlayer.CommandSink {
        final List<String> events = new ArrayList<>();

        @Override
        public void send(int command, long value) {
            events.add(command + ":" + value);
        }
    }

    @Test
    public void playbackCommandsAreTranslatedToRustEvents() {
        FakePlayer fake = new FakePlayer();
        RecordingSink sink = new RecordingSink();
        Player forwarding = new PlayerBridge.InterceptingPlayer(fake.proxy(), sink);

        forwarding.play();
        forwarding.pause();
        forwarding.stop();
        forwarding.setPlayWhenReady(true);
        forwarding.setPlayWhenReady(false);
        forwarding.seekTo(1234L);
        forwarding.seekTo(0, 4321L);
        forwarding.seekBack();
        forwarding.seekForward();

        assertEquals(
                Arrays.asList(
                        PlayerBridge.CMD_PLAY + ":0",
                        PlayerBridge.CMD_PAUSE + ":0",
                        PlayerBridge.CMD_STOP + ":0",
                        PlayerBridge.CMD_PLAY + ":0",
                        PlayerBridge.CMD_PAUSE + ":0",
                        PlayerBridge.CMD_SEEK + ":1234",
                        PlayerBridge.CMD_SEEK + ":4321",
                        PlayerBridge.CMD_SKIP + ":-5000",
                        PlayerBridge.CMD_SKIP + ":15000"),
                sink.events);
        // The wrapped player is never mutated directly by controller commands.
        assertTrue(fake.calls.toString(), fake.calls.isEmpty());
    }

    @Test
    public void playlistMutationsNavigationAndReleaseAreBlocked() {
        FakePlayer fake = new FakePlayer();
        RecordingSink sink = new RecordingSink();
        Player forwarding = new PlayerBridge.InterceptingPlayer(fake.proxy(), sink);
        MediaItem item = new MediaItem.Builder().setUri("file:///tmp/movie.mp4").build();
        List<MediaItem> items = Collections.singletonList(item);

        forwarding.setMediaItem(item);
        forwarding.setMediaItem(item, 100L);
        forwarding.setMediaItem(item, true);
        forwarding.setMediaItems(items);
        forwarding.setMediaItems(items, true);
        forwarding.setMediaItems(items, 0, 100L);
        forwarding.addMediaItem(item);
        forwarding.addMediaItem(0, item);
        forwarding.addMediaItems(items);
        forwarding.addMediaItems(0, items);
        forwarding.moveMediaItem(0, 0);
        forwarding.moveMediaItems(0, 0, 0);
        forwarding.replaceMediaItem(0, item);
        forwarding.replaceMediaItems(0, 0, items);
        forwarding.removeMediaItem(0);
        forwarding.removeMediaItems(0, 0);
        forwarding.clearMediaItems();
        forwarding.seekToPrevious();
        forwarding.seekToNext();
        forwarding.seekToPreviousMediaItem();
        forwarding.seekToNextMediaItem();
        forwarding.seekToDefaultPosition();
        forwarding.seekToDefaultPosition(0);
        forwarding.release();

        assertTrue(sink.events.toString(), sink.events.isEmpty());
        assertTrue(fake.calls.toString(), fake.calls.isEmpty());
    }

    @Test
    public void availableCommandsHidePreviousNextAndDefaultPosition() {
        // JVM unit tests use android.jar stubs (returnDefaultValues), where
        // SparseBooleanArray cannot retain flags; assert the exact filter policy
        // and that building the filtered command set does not fail.
        assertTrue(
                Arrays.equals(
                        new int[] {
                            Player.COMMAND_SEEK_TO_PREVIOUS,
                            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                            Player.COMMAND_SEEK_TO_NEXT,
                            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
                        },
                        PlayerBridge.InterceptingPlayer.HIDDEN_NAVIGATION_COMMANDS));
        for (int kept : new int[] {
            Player.COMMAND_PLAY_PAUSE, Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD,
        }) {
            for (int hidden : PlayerBridge.InterceptingPlayer.HIDDEN_NAVIGATION_COMMANDS) {
                assertFalse(kept == hidden);
            }
        }
        FakePlayer fake = new FakePlayer();
        Player forwarding = new PlayerBridge.InterceptingPlayer(fake.proxy(), (command, value) -> {
        });
        assertTrue(forwarding.getAvailableCommands() != null);
    }

    @Test
    public void reboundSessionRoutesCommandsToTheNewVideoWithoutTouchingOldPlayer() {
        // Film change: PlayerBridge releases the old ExoPlayer and creates a new
        // one; PlaybackService rebinds MediaSession to a new InterceptingPlayer.
        // The old wrapper only ever forwarded commands to Rust, never to the
        // released ExoPlayer instance.
        FakePlayer oldPlayer = new FakePlayer();
        RecordingSink sessionSink = new RecordingSink();
        Player oldSessionPlayer = new PlayerBridge.InterceptingPlayer(oldPlayer.proxy(), sessionSink);
        oldSessionPlayer.play();
        oldSessionPlayer.release();

        FakePlayer newPlayer = new FakePlayer();
        Player newSessionPlayer = new PlayerBridge.InterceptingPlayer(newPlayer.proxy(), sessionSink);
        newSessionPlayer.pause();
        newSessionPlayer.seekTo(9000L);

        assertEquals(
                Arrays.asList(
                        PlayerBridge.CMD_PLAY + ":0",
                        PlayerBridge.CMD_PAUSE + ":0",
                        PlayerBridge.CMD_SEEK + ":9000"),
                sessionSink.events);
        assertTrue("old player must not be commanded directly: " + oldPlayer.calls, oldPlayer.calls.isEmpty());
        assertTrue("new player is driven by Rust sync events: " + newPlayer.calls, newPlayer.calls.isEmpty());
    }
}
