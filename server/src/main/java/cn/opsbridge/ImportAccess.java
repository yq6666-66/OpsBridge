package cn.opsbridge;

import org.springframework.stereotype.Component;

@Component
public class ImportAccess {
    final Db db;
    ImportAccess(Db db){this.db=db;}
    public boolean active(String actor){
        return !db.rows("select 1 from staff where username=? and role_code='IMPLEMENTER' and enabled=true and import_until>current_timestamp and site_code='MAIN' and area_scope='*' and warehouse_scope='WH01'",actor).isEmpty();
    }
}
