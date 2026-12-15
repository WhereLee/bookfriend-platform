package com.bookfriend.foundation.order.persistence;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.lang.reflect.Method;
import java.util.Map;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.mapping.SqlSource;
import org.apache.ibatis.scripting.xmltags.XMLLanguageDriver;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

class OrderMapperSqlTest {

    @Test
    void annotationQueriesCompileAsDynamicSql() {
        Configuration configuration = new Configuration();
        XMLLanguageDriver driver = new XMLLanguageDriver();
        for (Method method : OrderMapper.class.getDeclaredMethods()) {
            Select select = method.getAnnotation(Select.class);
            if (select == null) {
                continue;
            }
            SqlSource source = driver.createSqlSource(configuration,
                    String.join(" ", select.value()), Map.class);
            assertNotNull(source, method.getName());
        }
    }
}
