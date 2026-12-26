package io.github.shenaba.pushweave;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Set;

public record PushRequest(Set<String> users, String companyId, Set<String> deptIds, Set<String> postIds,
                   Set<String> roleIds, Set<String> permissions, ObjectNode message) {
    public PushRequest {
        users = filter(users);
        deptIds = filter(deptIds);
        postIds = filter(postIds);
        roleIds = filter(roleIds);
        permissions = filter(permissions);
        if (companyId != null && companyId.isBlank()) {
            throw new IllegalArgumentException("Empty companyId");
        }
    }

    private static Set<String> filter(Set<String> values) {
        if (values == null) {
            return Set.of();
        }
        if (values.stream().anyMatch(v -> v == null || v.isBlank())) {
            throw new IllegalArgumentException("Empty filter value");
        }
        return Set.copyOf(values);
    }

    boolean hasTarget() {
        return !(users.isEmpty() && deptIds.isEmpty() && postIds.isEmpty()
                && roleIds.isEmpty() && permissions.isEmpty());
    }

    public boolean matches(String id, UserDirectory.Profile profile) {
        return (users.isEmpty() || users.contains(id))
                && (companyId == null || companyId.equals(profile.companyId()))
                && (deptIds.isEmpty() || (profile.deptId() != null && deptIds.contains(profile.deptId())))
                && Directory.intersects(postIds, profile.postIds())
                && Directory.intersects(roleIds, profile.roleIds())
                && Directory.intersects(permissions, profile.permissions());
    }
}
