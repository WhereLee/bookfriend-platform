package com.bookfriend.gateway.persistence.typehandler;

import com.bookfriend.gateway.common.money.Micros;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedJdbcTypes;
import org.apache.ibatis.type.MappedTypes;

/** MyBatis type handler mapping {@code BIGINT} columns to the {@link Micros} value object. */
@MappedTypes(Micros.class)
@MappedJdbcTypes(JdbcType.BIGINT)
public class MicrosTypeHandler extends BaseTypeHandler<Micros> {

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, Micros parameter, JdbcType jdbcType)
            throws SQLException {
        ps.setLong(i, parameter.amount());
    }

    @Override
    public Micros getNullableResult(ResultSet rs, String columnName) throws SQLException {
        long value = rs.getLong(columnName);
        return rs.wasNull() ? null : Micros.of(value);
    }

    @Override
    public Micros getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        long value = rs.getLong(columnIndex);
        return rs.wasNull() ? null : Micros.of(value);
    }

    @Override
    public Micros getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        long value = cs.getLong(columnIndex);
        return cs.wasNull() ? null : Micros.of(value);
    }
}
