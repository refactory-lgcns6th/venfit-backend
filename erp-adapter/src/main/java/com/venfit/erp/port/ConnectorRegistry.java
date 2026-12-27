package com.venfit.erp.port;

import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ConnectorRegistry {

    private final ErpConnector erpConnector;
    private final MailConnector mailConnector;

    public ConnectorRegistry(
            List<ErpConnector> erpConnectors,
            List<MailConnector> mailConnectors,
            @Value("${venfit.erp.connector}") String erpId,
            @Value("${venfit.mail.connector:}") String mailId) {
        this.erpConnector = select("ERP", erpConnectors, ErpConnector::id, erpId);
        String targetMailId =
                mailId == null || mailId.isBlank() ? erpConnector.defaultMailConnector() : mailId;
        this.mailConnector = select("메일", mailConnectors, MailConnector::id, targetMailId);
    }

    public ErpConnector erp() {
        return erpConnector;
    }

    public MailConnector mail() {
        return mailConnector;
    }

    private static <T> T select(
            String kind,
            List<T> connectors,
            java.util.function.Function<T, String> idOf,
            String targetId) {
        if (targetId == null || targetId.isBlank()) {
            throw new IllegalStateException(kind + " 커넥터 ID가 비어 있습니다.");
        }
        var matches = connectors.stream().filter(c -> targetId.equals(idOf.apply(c))).toList();
        if (matches.isEmpty()) {
            throw new IllegalStateException("지원하지 않는 " + kind + " 커넥터: " + targetId);
        }
        if (matches.size() > 1) {
            throw new IllegalStateException("중복된 " + kind + " 커넥터: " + targetId);
        }
        return matches.getFirst();
    }
}
