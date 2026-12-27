
package Gateway.loadbalancer;

import Gateway.model.BackendServer;
import Gateway.model.ServerMetrics;
import Gateway.registry.ServerRegistry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

public class DynamicLoadBalancer implements LoadBalancer {

    private final ServerRegistry registry;
    private static final double EPSILON = 1e-9;
    private static final double MAX_CONNECTIONS = 20.0;
    private int tieBreaker = 0;

    public DynamicLoadBalancer(ServerRegistry registry) {
        this.registry = registry;
    }

    private double safePercent(double value) {
        if (!Double.isFinite(value) || value < 0) {
            return 50.0;
        }
        return Math.min(100.0, value);
    }

    private double safeLatency(double value) {
        if (!Double.isFinite(value) || value < 0) {
            return 250.0;
        }
        return value;
    }

    @Override
    public synchronized BackendServer selectServer() {
        return selectServer(Collections.emptySet());
    }

    @Override
    public synchronized BackendServer selectServer(Set<String> excludedBackends) {

        double lowestScore = Double.MAX_VALUE;
        List<BackendServer> candidates = new ArrayList<>();

        for (BackendServer server : registry.getServers()) {

            if (!server.isAlive() || server.getMetrics() == null
                    || LoadBalancer.isExcluded(server, excludedBackends)) {
                continue;
            }

            ServerMetrics metrics = server.getMetrics();

            double normCpu = safePercent(
                    metrics.getCpuUsage()
            );

            double normRam = safePercent(
                    metrics.getRamUsage()
            );

            double normLatency = safeLatency(metrics.getLatency()) / 1000.0 * 100.0;
            double normConn = server.getActiveConnections() / MAX_CONNECTIONS * 100.0;

            double score =
                    0.35 * normCpu
                    + 0.30 * normRam
                    + 0.20 * normLatency
                    + 0.15 * normConn;

            if (score < lowestScore - EPSILON) {
                lowestScore = score;
                candidates.clear();
                candidates.add(server);

            } else if (Math.abs(score - lowestScore) <= EPSILON) {
                candidates.add(server);
            }
        }

        if (candidates.isEmpty()) {
            return null;
        }

        int index = Math.floorMod(
                tieBreaker++,
                candidates.size()
        );

        return candidates.get(index);
    }

    @Override
    public synchronized BackendServer selectServerForRequest() {
        return selectServerForRequest(Collections.emptySet());
    }

    @Override
    public synchronized BackendServer selectServerForRequest(Set<String> excludedBackends) {

        BackendServer server = selectServer(excludedBackends);

        if (server != null) {
            server.increaseConnections();
        }

        return server;
    }
}
