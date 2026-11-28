package org.ip.views.utr;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

class UtrAddressTest {
    @Test void savedDocumentAndTabHaveIndependentIdentities() {
        String token = UUID.randomUUID().toString();
        assertThat(UtrAddress.parse(UtrAddress.format(17L, token))).isEqualTo(new UtrAddress.Request(17L, token, null, false));
        assertThat(UtrAddress.parse(UtrAddress.format(null, token))).isEqualTo(new UtrAddress.Request(null, token, null, false));
        assertThat(UtrAddress.parse("/utr?id=17")).isEqualTo(new UtrAddress.Request(17L, null, null, false));
        assertThat(UtrAddress.parse(UtrAddress.format(17L, token, true))).isEqualTo(new UtrAddress.Request(17L, token, null, true));
    }
    @Test void ambiguousOrMalformedLinksAreRejected() {
        for (String address : List.of("/utr?id=0", "/utr?id=-1", "/utr?id=01", "/utr?id=1&id=2",
                "/utr?id=9223372036854775808", "/utr?tab=other", "/utr?draft=other", "/utr?sql=select",
                "/utr/unknown", "/utr?id=1#fragment", "https://other/utr?id=1", "/utr?edit=1", "/utr?id=1&edit=0")) {
            assertThatThrownBy(() -> UtrAddress.parse(address)).as(address).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
