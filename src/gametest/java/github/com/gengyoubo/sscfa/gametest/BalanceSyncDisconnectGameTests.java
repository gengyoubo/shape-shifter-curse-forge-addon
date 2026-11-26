package github.com.gengyoubo.sscfa.gametest;

import com.mojang.authlib.GameProfile;
import github.com.gengyoubo.sscfa.SscAddonForge;
import github.com.gengyoubo.sscfa.balance.BalanceIntegration;
import github.com.gengyoubo.sscfa.balance.ServerBalanceState;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * issue #3：balance 同步层在遍历在线玩家时断开玩家，断开在主线程同步执行 {@code PlayerList.remove}，
 * 遍历中的列表被修改，抛 ConcurrentModificationException 让服务器崩溃。
 *
 * <p>假玩家的 disconnect 是空操作，复现不了；这里用内存通道（EmbeddedChannel）上的真实连接造一个在线玩家，
 * 并先关闭通道，模拟「客户端连接已断、服务器还没处理掉线」的窗口——此时 disconnect 会立即移除玩家。
 * 两个用例放在不同批次，避免一个的断开掩盖另一个。</p>
 */
@GameTestHolder(SscAddonForge.MOD_ID)
@PrefixGameTestTemplate(false)
public final class BalanceSyncDisconnectGameTests {

    /** 同步超时检查（服务端 tick 末尾）断开未确认的玩家时不能崩溃。 */
    @GameTest(template = "gametest_floor", batch = "ssca_balance_cme_timeout")
    public static void syncTimeoutDisconnectDoesNotCrash(GameTestHelper helper) {
        ServerPlayer player = connectedPlayer(helper, "ssca_cme_timeout");
        try {
            @SuppressWarnings("unchecked")
            Map<UUID, Long> deadlines = (Map<UUID, Long>) field(BalanceIntegration.class, "syncDeadlines").get(null);
            deadlines.put(player.getUUID(), System.nanoTime() - 1); // 已超时
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        PlayerList list = helper.getLevel().getServer().getPlayerList();
        helper.succeedWhen(() -> helper.assertTrue(!list.getPlayers().contains(player),
                "timed-out player should be disconnected and removed"));
    }

    /** 重载广播时向不兼容客户端发送会断开它，同样不能在遍历中崩溃。 */
    @GameTest(template = "gametest_floor", batch = "ssca_balance_cme_reload")
    public static void reloadBroadcastDisconnectDoesNotThrow(GameTestHelper helper) {
        ServerPlayer player = connectedPlayer(helper, "ssca_cme_reload");
        var server = helper.getLevel().getServer();
        BalanceIntegration.onServerReload(server);
        helper.assertTrue(!server.getPlayerList().getPlayers().contains(player),
                "incompatible client should be disconnected and removed during the reload broadcast");
        helper.succeed();
    }

    /** 一个挂在已关闭内存通道上的真实在线玩家，balance 状态为「已加入、未确认」。 */
    private static ServerPlayer connectedPlayer(GameTestHelper helper, String name) {
        var level = helper.getLevel();
        var server = level.getServer();
        Connection connection = new Connection(PacketFlow.SERVERBOUND);
        EmbeddedChannel channel = new EmbeddedChannel(connection);
        ServerPlayer player = new ServerPlayer(server, level, new GameProfile(UUID.randomUUID(), name));
        new ServerGamePacketListenerImpl(server, connection, player);
        BlockPos pos = helper.absolutePos(new BlockPos(1, 1, 1));
        player.moveTo(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
        level.addNewPlayer(player);
        try {
            @SuppressWarnings("unchecked")
            List<ServerPlayer> players = (List<ServerPlayer>) field(PlayerList.class, "players").get(server.getPlayerList());
            @SuppressWarnings("unchecked")
            Map<UUID, ServerPlayer> byUuid = (Map<UUID, ServerPlayer>) field(PlayerList.class, "playersByUUID").get(server.getPlayerList());
            players.add(player);
            byUuid.put(player.getUUID(), player);
            ((ServerBalanceState) field(BalanceIntegration.class, "server").get(null)).playerJoined(player.getUUID());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("PlayerList/BalanceIntegration fields changed; update the game test", e);
        }
        channel.close(); // 客户端连接已断，服务器尚未处理掉线
        helper.assertTrue(server.getPlayerList().getPlayers().contains(player), "test player should be online");
        helper.assertTrue(!BalanceIntegration.isPlayerReady(player), "test player should not have acked the balance sync");
        return player;
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
