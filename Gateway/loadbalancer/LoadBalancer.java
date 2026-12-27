package Gateway.loadbalancer;

import Gateway.model.BackendServer;

import java.util.Collections;
import java.util.Set;

public interface LoadBalancer {
    BackendServer selectServer();

    default BackendServer selectServer(Set<String> excludedBackends) {
        return selectServer();
    }

    default BackendServer selectServerForRequest() {
        return selectServerForRequest(Collections.emptySet());
    }

    default BackendServer selectServerForRequest(Set<String> excludedBackends) {
        BackendServer server = selectServer(excludedBackends);

        if (server != null) {
            server.increaseConnections();
        }

        return server;
    }

    static boolean isExcluded(BackendServer server, Set<String> excludedBackends) {
        return excludedBackends != null
                && !excludedBackends.isEmpty()
                && excludedBackends.contains(server.getAddressKey());
    }
}