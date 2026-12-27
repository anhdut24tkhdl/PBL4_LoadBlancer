package Gateway.loadbalancer;

import Gateway.model.BackendServer;
import Gateway.registry.ServerRegistry;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Thuật toán Round Robin:
 * Phân phối lần lượt các request đến từng server đang hoạt động theo vòng tròn.
 */
public class RoundRobinLoadBalancer implements LoadBalancer {
    private final ServerRegistry registry;
    private final AtomicInteger counter = new AtomicInteger(0);

    public RoundRobinLoadBalancer(ServerRegistry registry) {
        this.registry = registry;
    }

    @Override
    public BackendServer selectServer() {
        return selectServer(Collections.emptySet());
    }

    @Override
    public BackendServer selectServer(Set<String> excludedBackends) {
        List<BackendServer> aliveServers = registry.getServers().stream()
                .filter(server -> server.isAlive() && !LoadBalancer.isExcluded(server, excludedBackends))
                .collect(Collectors.toList());

        if (aliveServers.isEmpty()) {
            return null;
        }

        // Lấy chỉ số tiếp theo và dùng modulo số lượng server đang alive
        int index = Math.floorMod(
                counter.getAndIncrement(),
                aliveServers.size()
        );
        return aliveServers.get(index);
    }
}
