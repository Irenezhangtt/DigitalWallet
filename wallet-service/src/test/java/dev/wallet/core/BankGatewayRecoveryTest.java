package dev.wallet.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.web.client.RestClient;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BankGatewayRecoveryTest {
    @Test void databaseClaimFailuresDoNotExhaustWorkerCapacity() {
        var db=mock(Db.class);
        when(db.rows(anyString())).thenReturn(List.of(Map.of("id","pending-test-operation")));
        when(db.transaction(any())).thenThrow(new DataAccessResourceFailureException("test database outage"));
        var metrics=new SimpleMeterRegistry();
        try {
            var gateway=new BankGateway(db,mock(WalletService.class),new ObjectMapper(),RestClient.builder(),metrics,"http://127.0.0.1:9","test-only-key",3);
            try {
                // More than the 64 available slots must still attempt work after a claim fails.
                for(int attempt=0;attempt<65;attempt++)
                    assertThatThrownBy(gateway::pending).isInstanceOf(DataAccessResourceFailureException.class);
                verify(db,times(65)).transaction(any());
            } finally { gateway.shutdown(); }
        } finally { metrics.close(); }
    }
}
