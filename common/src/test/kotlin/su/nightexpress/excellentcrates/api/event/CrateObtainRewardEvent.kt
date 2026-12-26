package su.nightexpress.excellentcrates.api.event

import com.esmpfun.antidupe.ledger.StubPlayerEvent
import org.bukkit.entity.Player

/** Stands in for the real plugin event, which is looked up by name. */
class CrateObtainRewardEvent(player: Player) : StubPlayerEvent(player)
