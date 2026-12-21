package com.bencodez.gravestonesplus.tests.storage;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.sql.*;
import java.lang.reflect.Field;
import java.util.UUID;
import org.bukkit.*;
import org.junit.jupiter.api.Test;
import com.bencodez.gravestonesplus.storage.GravesMySQLTable;
class CodecSqlCallerTest {
    @Test void encodingFailureNeverProducesAnEmptySqlValue() throws Exception {
        var record = new com.bencodez.gravestonesplus.storage.GravesConfig(java.util.UUID.randomUUID(), "Owner",
                null, new java.util.HashMap<>(), 17, "death", 123L, false, 0L, null, null, "CHEST");
        var method = record.getClass().getDeclaredMethod("encodedItemsForStorage");
        method.setAccessible(true);
        try (var codec = mockStatic(com.bencodez.gravestonesplus.storage.InventorySerializer.class)) {
            codec.when(() -> com.bencodez.gravestonesplus.storage.InventorySerializer.encode(any()))
                    .thenThrow(new java.io.IOException("synthetic"));
            var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> method.invoke(record));
            assertInstanceOf(java.io.UncheckedIOException.class, failure.getCause());
        }
    }
    static Field field(Class<?> type,String name)throws Exception {
        for(Class<?> current=type;current!=null;current=current.getSuperclass())try{var field=current.getDeclaredField(name);field.setAccessible(true);return field;}catch(NoSuchFieldException absent){}
        throw new NoSuchFieldException(name);
    }
    @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(ints={1,8,9,10,11})
    void actualSqlLoaderWithholdsDamagedRowWithoutWritingItAndContinuesWithHealthyRow(int suffix)throws Exception {
        try(var bukkit=mockStatic(Bukkit.class)) {
            var fixture=new CodecRecordFixture();fixture.availableWorld(bukkit);
            var table=mock(GravesMySQLTable.class,CALLS_REAL_METHODS);
            var mysqlField=field(GravesMySQLTable.class,"mysql");var mysql=mock(mysqlField.getType(),RETURNS_DEEP_STUBS);mysqlField.set(table,mysql);
            field(GravesMySQLTable.class,"tableName").set(table,"synthetic_graves");
            var connectionManager=mysql.getClass().getMethod("getConnectionManager").invoke(mysql);
            var connection=(Connection)connectionManager.getClass().getMethod("getConnection").invoke(connectionManager);
            var query=mock(PreparedStatement.class);var rows=mock(ResultSet.class);
            when(connection.prepareStatement(anyString())).thenReturn(query);when(query.executeQuery()).thenReturn(rows);
            when(rows.next()).thenReturn(true,true,false);
            when(rows.getString("player_uuid")).thenReturn("00000000-0000-4000-8000-000000000001");
            when(rows.getString("world_uuid")).thenReturn("00000000-0000-4000-8000-000000000002");
            when(rows.getString("items_encoded")).thenReturn(fixture.frame(suffix),fixture.frame(0));
            when(rows.getInt("exp")).thenReturn(17);when(rows.getLong("time")).thenReturn(123L);
            var loaded=table.loadAll(false);assertEquals(1,loaded.size());assertEquals(2,loaded.getFirst().getItems().size());assertEquals(17,loaded.getFirst().getExp());
            verify(query,never()).executeUpdate();verify(query,never()).execute();verify(connection,times(1)).prepareStatement(anyString());
        }
    }
}
