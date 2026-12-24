package cn.opsbridge;

import java.util.Collection;
import java.util.TreeSet;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Complete the main warehouse valuation in the same transaction as the import.
 *  ImportValidation has already locked the affected part records in code order. */
@Service
public class OpeningPosting {
    private final StockAccounting accounting;
    private final Db db;
    OpeningPosting(StockAccounting accounting,Db db){this.accounting=accounting;this.db=db;}

    @Transactional(propagation=Propagation.MANDATORY)
    public void complete(Collection<String> parts){
        for(String code:new TreeSet<>(parts)){
            Db.require(db.rows("select qty from stock_book where warehouse='WH01' and part_code=?",code).isEmpty(),
                "已有主仓账簿，请核对原期初流水 · "+code);
            for(var bin:db.rows("select bin from stock_ledger where part_code=? and kind='OPENING'",code))
                accounting.open(StockAccounting.MAIN,code,(String)bin.get("bin"));
            // Every bin has already been written. Posting once per material keeps
            // multiple bins in a single opening batch from being counted twice.
            accounting.lock(code);
        }
    }
}
