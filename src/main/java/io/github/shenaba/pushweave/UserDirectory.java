package io.github.shenaba.pushweave;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Supply a consistent startup snapshot from a file, database or identity service. */
@FunctionalInterface
public interface UserDirectory {
    Map<String, Profile> load();

    record Profile(String companyId, String deptId, Set<String> postIds, Set<String> roleIds, Set<String> permissions) {
        public Profile {
            postIds = sorted(postIds);
            roleIds = sorted(roleIds);
            permissions = sorted(permissions);
        }

        private static Set<String> sorted(Set<String> ids) {
            return ids == null ? Set.of() : Collections.unmodifiableSet(new TreeSet<>(ids));
        }
    }
}
