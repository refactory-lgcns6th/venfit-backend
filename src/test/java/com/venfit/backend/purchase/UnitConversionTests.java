package com.venfit.backend.purchase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.erpclient.ErpClient.Item;
import com.venfit.backend.erpclient.ErpClient.PackageRule;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.node.JsonNodeFactory;

class UnitConversionTests {

    @Test
    void returnsTheExactQuantityUnitAndEvidenceTogether() {
        Item item = new Item("A", null, null, "EA", new PackageRule("BOX", "2.500"), 2);
        var result = UnitConversion.calculate(new BigDecimal("0.500"), "BOX", item, null);
        assertThat(result.holdReason()).isNull();
        assertThat(result.preview())
                .isEqualTo(
                        new UnitConversion.Preview(
                                "1.250",
                                "EA",
                                new UnitConversion.Evidence(
                                        "ERP_PACK", "A", "BOX", "EA", "2.500")));
    }

    @ParameterizedTest
    @CsvSource({
        "BOX, EA, BOX, 2.500, , PRECISION_UNKNOWN",
        "BOX, EA, BOX, 2.500, 0, INEXACT_CONVERSION",
        "BOX, EA, BOX, 2.500, 1, INEXACT_CONVERSION",
        "BOX, EA, PALLET, 3, 3, CONVERSION_UNKNOWN",
        "BOX, EA, BOX, 0.1250, 3, CONVERSION_UNKNOWN",
        "EA, EA, BOX, 3, , PRECISION_UNKNOWN"
    })
    void blocksUnknownOrInexactConversions(
            String requested,
            String order,
            String pack,
            String packQty,
            Integer decimals,
            String reason) {
        Item item = new Item("A", null, null, order, new PackageRule(pack, packQty), decimals);
        var result = UnitConversion.calculate(new BigDecimal("0.500"), requested, item, null);
        assertThat(result.preview()).isNull();
        assertThat(result.holdReason()).isEqualTo(reason);
    }

    @Test
    void rejectsManualInputWheneverTheItemHasAPackageRule() {
        Item item = new Item("A", null, null, "EA", new PackageRule("BX", "100.000"), null);
        var manual =
                new UnitConversion.ManualConversion(
                        JsonNodeFactory.instance.stringNode("50.000"),
                        JsonNodeFactory.instance.stringNode("EA"));
        assertThatThrownBy(() -> UnitConversion.calculate(BigDecimal.ONE, "박스", item, manual))
                .isInstanceOf(ApiException.class)
                .extracting("code")
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    void rejectsTheReverseRuleThatWouldRequireNonTerminatingDivision() {
        Item item = new Item("A", null, null, "BOX", new PackageRule("BOX", "3.000"), 3);
        var result = UnitConversion.calculate(BigDecimal.ONE, "EA", item, null);
        assertThat(result.preview()).isNull();
        assertThat(result.holdReason()).isEqualTo("CONVERSION_UNKNOWN");
    }
}
