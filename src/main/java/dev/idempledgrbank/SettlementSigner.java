package dev.idempledgrbank;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Signs the exact bytes of a settlement file with the simulated bank's private key. */
@Component
class SettlementSigner {
    private final PrivateKey key;

    SettlementSigner(@Value("${bank.simulator.settlement-private-key:}") String encodedKey)
            throws GeneralSecurityException {
        this.key = encodedKey.isBlank() ? null : KeyFactory.getInstance("Ed25519")
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(encodedKey.strip())));
    }

    String sign(byte[] file) {
        if (key == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Set bank.simulator.settlement-private-key to export signed files");
        }
        try {
            Signature signature = Signature.getInstance("Ed25519");
            signature.initSign(key);
            signature.update(file);
            return Base64.getEncoder().encodeToString(signature.sign());
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("The settlement file could not be signed", error);
        }
    }
}
