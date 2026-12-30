package com.beancounter.position.accumulation

import com.beancounter.common.model.Position
import com.beancounter.common.model.Positions
import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnType
import org.springframework.stereotype.Service

/**
 * Logic to accumulate a buy transaction into a position.
 */
@Service
class WithdrawalBehaviour(
    val cashAccumulator: CashAccumulator
) : AccumulationStrategy {
    override val supportedType: TrnType
        get() = TrnType.WITHDRAWAL

    override fun accumulate(
        trn: Trn,
        positions: Positions,
        position: Position
    ): Position {
        val cashPosition =
            getCashPosition(
                trn,
                position,
                positions
            )
        return cashAccumulator.accumulate(
            cashPosition,
            position,
            trn
        )
    }
}