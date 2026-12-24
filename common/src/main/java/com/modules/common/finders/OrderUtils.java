package com.modules.common.finders;

import com.modules.common.model.Comand;
import com.modules.common.model.ComandHistoryEntry;
import com.modules.common.model.EntityLog;
import com.modules.common.model.enums.ComandStatus;

import java.util.List;

public interface OrderUtils {
    List<Comand> findByTableSessionIdAndIdAgencyAndStatusIn(String sessionId, long idAgency, List<String> comandStatuses);
    List<Comand> saveAll(List<Comand> comands);
    List<EntityLog<?>> saveAllLogs(List<EntityLog<?>> logs);

    /**
     * Cambio stato condizionale (solo status + updatedAt): aggiorna le comande indicate dell'agency il cui stato
     * attuale è tra {@code fromStatuses}. Non sovrascrive gli altri campi (es. paid scritto dal webhook).
     * @return numero di comande aggiornate
     */
    long updateStatusIfIn(List<String> comandIds, long idAgency, List<ComandStatus> fromStatuses, ComandStatus newStatus);

    /** Come sopra, aggiungendo nello stesso update la voce {@code history} allo storico (null = nessuna voce). */
    long updateStatusIfIn(List<String> comandIds, long idAgency, List<ComandStatus> fromStatuses, ComandStatus newStatus,
                          ComandHistoryEntry history);

    /**
     * Annulla (DELETED) la comanda se è ancora nello stato {@code from} e nessuno l'ha pagata nel frattempo: la
     * condizione è nello stesso update, quindi un pagamento appena registrato vince sempre.
     * @return true se la comanda è stata annullata ora
     */
    boolean cancelIfUnpaid(String comandId, long idAgency, ComandStatus from, ComandHistoryEntry history);

}
