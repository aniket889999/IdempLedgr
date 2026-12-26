package dev.idempledgr.settlement;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SignatureException;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Accepts a settlement file only if the bank signed these exact bytes. The ledger holds only the bank's
 * public key, so it can check a signature but never make one.
 */
@Component
class BankSignature {
    private final PublicKey key;

    BankSignature(@Value("${idempledgr.bank.settlement-public-key:}") String encodedKey)
            throws GeneralSecurityException {
        this.key = encodedKey.isBlank() ? null : KeyFactory.getInstance("Ed25519")
                .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(encodedKey.strip())));
    }

    void require(String signature, byte[] file) {
        if (key == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Set idempledgr.bank.settlement-public-key before importing settlement files");
        }
        if (signature == null || signature.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "The bank's signature is missing. No row was applied");
        }
        if (!matches(signature.strip(), file)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "The bank did not sign this file. No row was applied");
        }
    }

    private boolean matches(String signature, byte[] file) {
        try {
            Signature check = Signature.getInstance("Ed25519");
            check.initVerify(key);
            check.update(file);
            return check.verify(Base64.getDecoder().decode(signature));
        } catch (SignatureException | IllegalArgumentException malformed) {
            return false;
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Java must provide Ed25519", error);
        }
    }
}
