package dev.wallet.common;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
class SignaturesTest {
    @Test void signatureAuthenticatesExactUtf8BodyAndTimestamp(){
        String body="{\"name\":\"张三\",\"amount\":1250}";
        var signature=Signatures.sign("test-only-secret","1800036091",body);
        assertThat(signature).matches("[0-9a-f]{64}");
        assertThat(Signatures.equal(signature,Signatures.sign("test-only-secret","1800036091",body))).isTrue();
        assertThat(Signatures.equal(signature,Signatures.sign("test-only-secret","1800036092",body))).isFalse();
        assertThat(Signatures.equal(signature,Signatures.sign("test-only-secret","1800036091",body+" "))).isFalse();
        assertThat(Signatures.equal(signature,Signatures.sign("other-test-secret","1800036091",body))).isFalse();
        assertThat(Signatures.equal(signature,null)).isFalse();
    }
}
