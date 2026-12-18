package org.imtp.engine.connection

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.imtp.engine.DiscoveryMode
import org.imtp.engine.LoadBalancerMode
import org.imtp.protocol.dto.ServiceEndpointDto
import kotlin.random.Random

interface NodeSelector {
    fun select(candidates: List<ServiceEndpointDto>, exclude: Set<ServiceEndpointDto>): ServiceEndpointDto?
}

class RandomNodeSelector(private val random: Random = Random.Default) : NodeSelector {
    override fun select(
        candidates: List<ServiceEndpointDto>,
        exclude: Set<ServiceEndpointDto>,
    ): ServiceEndpointDto? {
        if (candidates.isEmpty()) return null
        val healthy = candidates.filterNot { it in exclude }
        val pool = healthy.ifEmpty { candidates }
        return pool[random.nextInt(pool.size)]
    }
}

class RoundRobinNodeSelector : NodeSelector {
    private var index = 0

    override fun select(
        candidates: List<ServiceEndpointDto>,
        exclude: Set<ServiceEndpointDto>,
    ): ServiceEndpointDto? {
        if (candidates.isEmpty()) return null
        val healthy = candidates.filterNot { it in exclude }
        val pool = healthy.ifEmpty { candidates }
        val chosen = pool[index % pool.size]
        index = (index + 1) and Int.MAX_VALUE
        return chosen
    }
}

interface EndpointProvider {
    suspend fun nextEndpoint(): ServiceEndpointDto
    suspend fun markFailed(endpoint: ServiceEndpointDto)
    suspend fun resetFailures()
}

class DefaultEndpointProvider(
    private val discoveryMode: DiscoveryMode,
    private val hostEndpoint: ServiceEndpointDto,
    private val loadBalancerMode: LoadBalancerMode = LoadBalancerMode.ROUND_ROBIN,
    private val clusterDiscoverer: suspend () -> List<ServiceEndpointDto> = { emptyList() },
) : EndpointProvider {
    private val mutex = Mutex()
    private val selector: NodeSelector = when (loadBalancerMode) {
        LoadBalancerMode.RANDOM -> RandomNodeSelector()
        LoadBalancerMode.ROUND_ROBIN -> RoundRobinNodeSelector()
    }
    private var cachedEndpoints: List<ServiceEndpointDto> = emptyList()
    private val failedEndpoints = mutableSetOf<ServiceEndpointDto>()

    override suspend fun nextEndpoint(): ServiceEndpointDto = mutex.withLock {
        if (discoveryMode == DiscoveryMode.HOST) {
            return@withLock hostEndpoint
        }
        val available = cachedEndpoints.filterNot { it in failedEndpoints }
        if (available.isEmpty()) {
            val fresh = runCatching { clusterDiscoverer() }.getOrDefault(emptyList())
            if (fresh.isNotEmpty()) {
                cachedEndpoints = fresh
                failedEndpoints.clear()
            } else if (cachedEndpoints.isNotEmpty()) {
                failedEndpoints.clear()
            }
        }
        selector.select(cachedEndpoints, failedEndpoints) ?: hostEndpoint
    }

    override suspend fun markFailed(endpoint: ServiceEndpointDto) = mutex.withLock {
        if (discoveryMode == DiscoveryMode.CLUSTER) {
            failedEndpoints.add(endpoint)
        }
    }

    override suspend fun resetFailures() = mutex.withLock {
        failedEndpoints.clear()
    }
}
