package dev.idempledgr.drunix;

import java.util.Set;
import org.hyperledger.fabric.contract.Context;
import org.hyperledger.fabric.contract.ContractInterface;
import org.hyperledger.fabric.contract.annotation.Contract;
import org.hyperledger.fabric.contract.annotation.Default;
import org.hyperledger.fabric.contract.annotation.Transaction;
import org.hyperledger.fabric.shim.ChaincodeException;
import org.json.JSONObject;

@Contract(name = "Finality")
@Default
public final class FinalityContract implements ContractInterface {
    private static final Set<String> RESULTS = Set.of("SUCCESS", "REFUNDED", "FAILED");

    @Transaction(intent = Transaction.TYPE.SUBMIT)
    public String recordFinal(Context context, String recordId, String result, String evidenceHash) {
        requireId(recordId);
        if (!RESULTS.contains(result) || !evidenceHash.matches("[0-9a-f]{64}")) {
            throw new ChaincodeException("Expected a final result and a lowercase HMAC-SHA256 value");
        }
        String saved = context.getStub().getStringState(recordId);
        if (!saved.isEmpty()) {
            if (!new JSONObject(saved).getString("result").equals(result)) {
                throw new ChaincodeException("FINAL_RESULT_CONFLICT");
            }
            return saved;
        }
        // Drunix's sample SQL state store requires JSON. Both fields were validated above.
        String value = String.format("{\"result\":\"%s\",\"evidenceHash\":\"%s\"}", result, evidenceHash);
        context.getStub().putStringState(recordId, value);
        return value;
    }

    @Transaction(intent = Transaction.TYPE.EVALUATE)
    public String getFinal(Context context, String recordId) {
        requireId(recordId);
        return context.getStub().getStringState(recordId);
    }

    private static void requireId(String id) {
        if (!id.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}:P[1-9][0-9]*")) {
            throw new ChaincodeException("Expected a run UUID and a payment number");
        }
    }
}
