package io.github.shenaba.pushweave.netty.manager;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.shenaba.pushweave.PushRequest;
import io.github.shenaba.pushweave.model.UserSession;
import io.netty.channel.Channel;

import java.util.Map;
import java.util.Set;

/** One local channel registry per node. Presence is advisory and never gates persistence. */
public interface SessionManager {
    void bindUser(Channel channel, UserSession session);

    void removeChannel(Channel channel);

    void checkOnline(Channel channel);

    long onlineCount(String userId);

    boolean match(Channel channel, PushRequest send);

    Set<Channel> getAllLocalChannels();

    Set<Channel> channelsInCompany(String companyId);

    Map<String, Set<Channel>> getUserChannelMap();

    void sendMessage(Channel channel, ObjectNode message);
}
