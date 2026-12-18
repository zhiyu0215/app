package io.github.cherycontrol

import org.junit.Assert.assertEquals
import org.junit.Test

class ChinaDistrictsTest {
 /** 解析包 qs.g：标签长度超过 6 个字时用短名（区县名），否则用完整标签。 */
 @Test fun longLabelsCollapseToDistrictName() {
  assertEquals("浦东新区",ChinaDistricts.display(ChinaDistricts.Place("上海市浦东新区","浦东新区",31.2304,121.4737)))
  assertEquals("勃利县",ChinaDistricts.display(ChinaDistricts.Place("七台河市勃利县","勃利县",130.592009,45.755856)))
 }

 @Test fun shortLabelsStayComplete() {
  assertEquals("黄浦区",ChinaDistricts.display(ChinaDistricts.Place("黄浦区","黄浦区",121.484,31.231)))
  assertEquals("七台河市",ChinaDistricts.display(ChinaDistricts.Place("七台河市","七台河市",131.0,45.8)))
 }

 @Test fun sixCharactersStillUsesFullLabel() {
  assertEquals("123456",ChinaDistricts.display(ChinaDistricts.Place("123456","短",0.0,0.0)))
 }
}
