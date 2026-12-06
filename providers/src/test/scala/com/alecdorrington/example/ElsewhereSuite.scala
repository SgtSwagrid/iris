// Outside Iris's package, and apart from core's tests, whose types these are.
package com.alecdorrington.example

import com.alecdorrington.iris.query.*
import io.circe.parser.parse
import munit.FunSuite

class ElsewhereSuite extends FunSuite:

  test("a type compiled earlier is described where it is derived"):
    assertEquals(
      Right(Schema[Pair[String]].json),
      parse("""{"description":"A pair of a kind.\n\nIts halves are alike.",
        "type":"object","properties":{
          "first":{"description":"The first of them.","type":"string"},
          "second":{"type":"string"}},
        "required":["first","second"],"additionalProperties":false}"""),
    )

  test("a type compiled earlier is described where it is converted to"):
    assertEquals(
      Schema[Int]
        .imap(Grade(_))(_.value)
        .json
        .hcursor
        .get[String]("description"),
      Right("A grade."),
    )
