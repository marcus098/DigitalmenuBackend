package com.modules.ordermodule.service;

import com.modules.common.model.ComandCheckout;
import com.modules.common.model.ComandHistoryEntry;
import com.modules.common.model.enums.ComandStatus;
import com.modules.common.model.enums.ComandWaiterType;
import com.modules.ordermodule.model.ComandJpa;
import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.UpdateDefinition;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Collezione "comand" finta con una sola comanda: valuta DAVVERO le condizioni degli update (uguaglianza, $ne, $in,
 * $exists, $gte, $lte) e applica $set e $unset, uno alla volta come fa Mongo. Serve a provare i "confronta e cambia" senza database.
 */
public class FakeComandCollection {

    private final Map<String, Object> doc = new HashMap<>();
    public final MongoTemplate mongo = mock(MongoTemplate.class);

    public FakeComandCollection(String id, long idAgency, ComandStatus status) {
        doc.put("_id", id);
        doc.put("idAgency", idAgency);
        doc.put("status", status.name());
        doc.put("updatedAt", LocalDateTime.now());
        when(mongo.updateFirst(any(Query.class), any(UpdateDefinition.class), anyString())).thenAnswer(inv ->
                update(((Query) inv.getArgument(0)).getQueryObject(), ((UpdateDefinition) inv.getArgument(1)).getUpdateObject()));
        when(mongo.find(any(Query.class), eq(ComandJpa.class), anyString())).thenAnswer(inv -> {
            synchronized (this) {
                return matches(((Query) inv.getArgument(0)).getQueryObject()) ? List.of(read()) : List.of();
            }
        });
    }

    public synchronized FakeComandCollection set(String field, Object value) {
        doc.put(field, value);
        return this;
    }

    public synchronized Object get(String field) {
        return doc.get(field);
    }

    private synchronized UpdateResult update(Document query, Document update) {
        if (!matches(query)) return UpdateResult.acknowledged(0, 0L, null);
        if (update.get("$set") instanceof Document set) doc.putAll(set);
        if (update.get("$unset") instanceof Document unset) unset.keySet().forEach(doc::remove);
        return UpdateResult.acknowledged(1, 1L, null);
    }

    private boolean matches(Document query) {
        return query.entrySet().stream().allMatch(e -> matches(doc.get(e.getKey()), e.getValue()));
    }

    private static boolean matches(Object actual, Object condition) {
        if (!(condition instanceof Document ops)) return Objects.equals(actual, condition);
        return ops.entrySet().stream().allMatch(op -> switch (op.getKey()) {
            case "$ne" -> !Objects.equals(actual, op.getValue());
            case "$in" -> ((Collection<?>) op.getValue()).contains(actual);
            case "$exists" -> (actual != null) == (Boolean) op.getValue();
            case "$gte" -> actual != null && !((LocalDateTime) actual).isBefore((LocalDateTime) op.getValue());
            case "$lte" -> actual != null && !((LocalDateTime) actual).isAfter((LocalDateTime) op.getValue());
            default -> throw new IllegalArgumentException("Operatore non previsto: " + op.getKey());
        });
    }

    /** Copia della comanda com'è ora (come una lettura dal database: non cambia con gli update successivi). */
    @SuppressWarnings("unchecked")
    public synchronized ComandJpa read() {
        ComandJpa c = new ComandJpa();
        c.setId((String) doc.get("_id"));
        c.setIdAgency((Long) doc.get("idAgency"));
        c.setStatus(ComandStatus.valueOf((String) doc.get("status")));
        c.setCreatedAt((LocalDateTime) doc.get("createdAt"));
        c.setComandWaiterType((ComandWaiterType) doc.get("comandWaiterType"));
        c.setPaid((Boolean) doc.get("paid"));
        c.setPaidAt((LocalDateTime) doc.get("paidAt"));
        c.setPaymentAuthorized((Boolean) doc.get("paymentAuthorized"));
        c.setPaymentIntentId((String) doc.get("paymentIntentId"));
        c.setAuthorizationCanceled((Boolean) doc.get("authorizationCanceled"));
        c.setRefunded((Boolean) doc.get("refunded"));
        c.setCheckout((ComandCheckout) doc.get("checkout"));
        c.setRefundOnCancel((Boolean) doc.get("refundOnCancel"));
        c.setRefundRequested((Boolean) doc.get("refundRequested"));
        c.setRefundFailed((Boolean) doc.get("refundFailed"));
        c.setHistory((List<ComandHistoryEntry>) doc.get("history"));
        return c;
    }
}
