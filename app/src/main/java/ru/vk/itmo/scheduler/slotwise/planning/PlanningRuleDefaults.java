package ru.vk.itmo.scheduler.slotwise.planning;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import ru.vk.itmo.scheduler.slotwise.domain.TimeGrid;
import ru.vk.itmo.scheduler.slotwise.domain.Weights;
import ru.vk.itmo.scheduler.slotwise.planning.api.dto.SessionRules;
import ru.vk.itmo.scheduler.slotwise.solving.SolverAlgorithm;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

@Component
@RequiredArgsConstructor
public class PlanningRuleDefaults {
    private static final Set<String> WEIGHT_KEYS = Set.of("S1", "S2", "S3", "S4", "S5");
    private final JsonMapper json;

    public SessionRules.Response response(PlanningSessionEntity session, SessionRuleEntity entity) {
        var defaults = Weights.DEFAULT;
        Map<String, Integer> weights = new TreeMap<>(Map.of("S1", defaults.teacherGaps(), "S2", defaults.commissionLoadSpread(),
                "S3", defaults.undesirableTime(), "S4", defaults.teacherRoomChanges(), "S5", defaults.movedEvents()));
        if (entity != null) {
            var stored = json.readTree(entity.getWeights());
            for (String key : WEIGHT_KEYS) {
                if (stored.has(key)) {
                    weights.put(key, stored.get(key).intValue());
                }
            }
        }
        var contractWeights = new SessionRules.Weights(weights.get("S1"), weights.get("S2"), weights.get("S3"),
                weights.get("S4"), weights.get("S5"));
        return new SessionRules.Response(session.getVersion(), session.getInputVersion(), TimeGrid.DEFAULT_SLOT_MINUTES,
                contractWeights, entity == null ? 15 : entity.getRoomChangeBufferMinutes(),
                entity == null ? SolverAlgorithm.GREEDY : entity.getDefaultAlgorithm(),
                entity == null ? 60 : entity.getTimeLimitSeconds(), entity == null ? 0 : entity.getSeed());
    }
}
