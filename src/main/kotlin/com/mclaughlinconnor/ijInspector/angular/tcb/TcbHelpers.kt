package com.mclaughlinconnor.ijInspector.angular.tcb

import com.intellij.lang.javascript.JSTokenTypes
import com.intellij.lang.javascript.JavaScriptParserBundle
import com.intellij.lang.javascript.psi.*
import com.intellij.lang.javascript.psi.ecma6.JSStringTemplateExpression
import com.intellij.lang.javascript.psi.ecmal4.JSAttributeList
import com.intellij.lang.javascript.psi.ecmal4.JSAttributeList.ModifierType
import com.intellij.lang.javascript.psi.ecmal4.JSAttributeListOwner
import com.intellij.lang.javascript.psi.types.JSEvaluableType
import com.intellij.lang.javascript.psi.types.typescript.TypeScriptCompilerType
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.impl.source.tree.LeafPsiElement
import com.intellij.psi.util.elementType
import com.intellij.psi.util.siblings
import com.intellij.psi.util.startOffset
import com.intellij.util.applyIf
import com.intellij.util.asSafely
import com.intellij.util.containers.sequenceOfNotNull
import org.angular2.codeInsight.attributes.Angular2AttributeValueProvider.Companion.ANIMATE_ENTER_ATTR
import org.angular2.codeInsight.attributes.Angular2AttributeValueProvider.Companion.ANIMATE_LEAVE_ATTR
import org.angular2.codeInsight.config.Angular2TypeCheckingConfig.ControlFlowPreventingContentProjectionKind
import org.angular2.codeInsight.controlflow.Angular2ControlFlowBuilder.Companion.NG_TEMPLATE_CONTEXT_GUARD
import org.angular2.codeInsight.controlflow.Angular2ControlFlowBuilder.Companion.NG_TEMPLATE_GUARD_PREFIX
import org.angular2.codeInsight.template.Angular2StandardSymbolsScopesProvider
import org.angular2.entities.*
import org.angular2.entities.Angular2EntityUtils.NG_ACCEPT_INPUT_TYPE_PREFIX
import org.angular2.entities.Angular2EntityUtils.TEMPLATE_REF
import org.angular2.entities.source.Angular2SourceDirectiveProperty
import org.angular2.lang.Angular2LangUtil
import org.angular2.lang.Angular2LangUtil.`$IMPLICIT`
import org.angular2.lang.Angular2LangUtil.ANGULAR_CORE_PACKAGE
import org.angular2.lang.Angular2LangUtil.AngularVersion
import org.angular2.lang.Angular2LangUtil.OUTPUT_CHANGE_SUFFIX
import org.angular2.lang.expr.psi.Angular2PipeExpression
import org.angular2.lang.expr.psi.Angular2PipeReferenceExpression
import org.angular2.lang.expr.psi.Angular2RecursiveVisitor
import org.angular2.lang.html.parser.Angular2AttributeNameParser
import org.angular2.lang.selector.Angular2DirectiveSimpleSelector.Companion.createElementCssSelector
import org.angular2.lang.selector.Angular2SelectorMatcher
import org.angular2.web.scopes.INPUT_BINDING_FUN
import org.angular2.web.scopes.OUTPUT_BINDING_FUN
import org.angular2.web.scopes.TWO_WAY_BINDING_FUN

internal data class TcbBoundAttribute(
  val attribute: `TmplAstBoundAttribute|TmplAstTextAttribute`,
  val inputs: List<TcbBoundAttributeInput>,
)

internal data class TcbBoundAttributeInput(
  val fieldName: String?,
  val required: Boolean,
  val transformType: JSType?,
  val isSignal: Boolean,
  val isTwoWayBinding: Boolean,
  val isCoerced: Boolean,
  val isRestricted: Boolean,
)

/**
 * Call the type constructor of a directive instance on a given template node, inferring a type for
 * the directive instance from any bound inputs.
 */
internal fun tcbCallTypeCtor(dir: TmplDirectiveMetadata, tcb: Context, inputs: Collection<TcbDirectiveInput>): Expression {
  val typeCtor = tcb.env.typeCtorFor(dir)

  // Construct an array in `ts.PropertyAssignment`s for each in the directive"s inputs.
  val members = inputs.map { input ->
    if (input is TcbDirectiveBoundInput) {
      // For bound inputs, the property is assigned the binding expression.
      var expr = widenBinding(input.expression, tcb)

      if (input.isTwoWayBinding && tcb.env.config.allowSignalsInTwoWayBindings) {
        expr = unwrapWritableSignal(expr, tcb)
      }

      Expression {
        append("\"${input.field}\": ")
        append(expr)
      }
    }
    else {
      // A type constructor is required to be called with all input properties, so any unset
      // inputs are simply assigned a value of type `any` to ignore them.
      Expression("\"${input.field}\": $ANY_EXPRESSION")
    }
  }

  // Call the `ngTypeCtor` method on the directive class, with an object literal argument created
  // from the matched inputs.
  return Expression {
    append(typeCtor)
    append("({")
    members.forEachIndexed { index, expr ->
      if (index > 0) {
        append(", ")
      }
      append(expr)
    }
    append("})")
  }
}

internal fun getBoundAttributes(directive: TmplDirectiveMetadata, node: `TmplAstElement|TmplAstTemplate`): List<TcbBoundAttribute> {
  val boundInputs = mutableListOf<TcbBoundAttribute>()

  val directiveInputs = directive.inputs

  fun processAttribute(attr: `TmplAstBoundAttribute|TmplAstTextAttribute`) {
    // Skip non-property bindings.
    if (attr is TmplAstBoundAttribute && attr.type != BindingType.Property &&
        attr.type != BindingType.TwoWay) {
      return
    }

    // Skip the attribute if the directive does not have an input for it.
    val inputs = directiveInputs[attr.name]?.let { listOf(it) }

    if (inputs != null) {
      boundInputs.add(TcbBoundAttribute(
        attribute = attr,
        inputs = inputs.map { input ->
          TcbBoundAttributeInput(
            fieldName = input.fieldName,
            required = input.required,
            transformType = input.transformParameterType,
            isSignal = input.isSignalProperty,
            isTwoWayBinding = attr is TmplAstBoundAttribute && attr.type == BindingType.TwoWay,
            isCoerced = input.isCoerced,
            isRestricted = (input as? Angular2SourceDirectiveProperty)?.sources?.any {
              it is JSAttributeListOwner && it is JSRecordType.PropertySignature &&
              (it.attributeList?.hasModifier(ModifierType.READONLY) == true || it.accessType != JSAttributeList.AccessType.PUBLIC)
            } == true
          )
        }
      ))
    }
  }

  node.inputs.values.forEach(::processAttribute)
  node.attributes.values.forEach(::processAttribute)
  if (node is TmplAstTemplate) {
    node.templateAttrs.forEach(::processAttribute)
  }

  return boundInputs
}

/**
 * Translates the given attribute binding to a `Expression`.
 */
internal fun translateInput(attr: `TmplAstBoundAttribute|TmplAstTextAttribute`, tcb: Context, scope: Scope): Expression =
  if (attr is TmplAstBoundAttribute) {
    // Produce an expression representing the value of the binding.
    when {
      attr.value == null && attr.isStructuralDirective ->
        Expression("\"\"")
      attr.value == null || attr.value is JSEmptyExpression ->
        Expression("undefined")
      else ->
        tcbExpression(attr.value, tcb, scope, attr.valueMappingOffset)
    }
  }
  else {
    // For regular attributes with a static string value, use the represented string literal.
    Expression("\"${(attr as TmplAstTextAttribute).value}\"")
  }

/**
 * Potentially widens the type in `expr` according to the type-checking configuration.
 */
internal fun widenBinding(expr: Expression, tcb: Context): Expression {
  if (!tcb.env.config.checkTypeOfInputBindings) {
    // If checking the type of bindings is disabled, cast the resulting expression to 'any'
    // before the assignment.
    return tsCastToAny(expr)
  }
  else if (!tcb.env.config.strictNullInputBindings) {
    if (ts.isObjectLiteralExpression(expr) || ts.isArrayLiteralExpression(expr)) {
      // Object literals and array literals should not be wrapped in non-null assertions as that
      // would cause literals to be prematurely widened, resulting in type errors when assigning
      // into a literal type.
      return expr
    }
    else {
      // If strict null checks are disabled, erase `null` and `undefined` from the type by
      // wrapping the expression in a non-null assertion.
      return Expression { append(expr).append("!") }
    }
  }
  else {
    // No widening is requested, use the expression as is.
    return expr
  }
}

/**
 * Wraps an expression in an `unwrapSignal` call which extracts the signal"s value.
 */
internal fun unwrapWritableSignal(expression: Expression, tcb: Context): Expression {
  val unwrapRef = tcb.env.referenceExternalSymbol(
    R3Identifiers.unwrapWritableSignal.moduleName, R3Identifiers.unwrapWritableSignal.name)
  return Expression { append(unwrapRef).append("(").append(expression).append(")") }
}

internal sealed interface TcbDirectiveInput {
  val field: String
}

/**
 * An input binding that corresponds with a field of a directive.
 */
internal data class TcbDirectiveBoundInput(
  /**
   * The name of a field on the directive that is set.
   */
  override val field: String,

  /**
   * The `Expression` corresponding with the input binding expression.
   */
  val expression: Expression,

  /**
   * The source span of the full attribute binding.
   */
  val sourceSpan: TextRange,

  /**
   * Whether the binding is part of a two-way binding.
   */
  val isTwoWayBinding: Boolean,
) : TcbDirectiveInput

/**
 * Indicates that a certain field of a directive does not have a corresponding input binding.
 */
internal data class TcbDirectiveUnsetInput(
  /**
   * The name of a field on the directive for which no input binding is present.
   */
  override val field: String,
) : TcbDirectiveInput


internal fun tsCastToAny(expr: Expression): Expression {
  // Wrap `expr` in parentheses if needed (see `SAFE_TO_CAST_WITHOUT_PARENS` above).
  //if (!SAFE_TO_CAST_WITHOUT_PARENS.has(expr.kind)) {
  //  expr = ts.factory.createParenthesizedExpression(expr)
  //}

  // The outer expression is always wrapped in parentheses.
  return Expression {
    append("((")
    append(expr)
    append(") as any)")
  }
}

/**
 * Create a `ts.VariableStatement` which declares a variable without explicit initialization.
 *
 * The initializer `null!` is used to bypass strict variable initialization checks.
 *
 * Unlike with `tsCreateVariable`, the type of the variable is explicitly specified.
 */

internal fun tsDeclareVariable(
  id: Identifier, type: Expression, initializer: Expression? = null,
  types: Boolean = true, ofDir: Angular2Directive? = null,
  ignoreDiagnostics: Boolean = false,
): Statement {
  // When we create a variable like `var _t1: boolean = null!`, TypeScript actually infers `_t1`
  // to be `never`, instead of a `boolean`. To work around it, we cast the value
  // in the initializer, e.g. `var _t1 = null! as boolean;`.
  return Statement {
    append("var ")
    append(
      id, id.sourceSpan, supportTypes = types, diagnosticsRange = id.sourceSpan.takeIf { !ignoreDiagnostics },
      varOfDirective = ofDir,
    )
    if (initializer != null) {
      append(" : ").append(type).append(" = ").append(initializer).append(";")
    }
    else {
      append(" = null! as ").append(type).append(";")
    }
  }
}

/**
 * Creates a `ts.TypeQueryNode` for a coerced input.
 *
 * For example: `typeof MatInput.ngAcceptInputType_value`, where MatInput is `typeName` and `value`
 * is the `coercedInputName`.
 *
 * @param typeName The `EntityName` of the Directive where the static coerced input is defined.
 * @param coercedInputName The field name of the coerced input.
 */
internal fun tsCreateTypeQueryForCoercedInput(typeName: Expression, coercedInputName: String): Expression {
  return Expression {
    append("typeof ").append(typeName).append(".$NG_ACCEPT_INPUT_TYPE_PREFIX${coercedInputName}")
  }
}

/**
 * Create a `ts.VariableStatement` that initializes a variable with a given expression.
 *
 * Unlike with `tsDeclareVariable`, the type of the variable is inferred from the initializer
 * expression.
 */
internal fun tsCreateVariable(
  id: Identifier, initializer: Expression,
  types: Boolean = true,
  ofDir: Angular2Directive? = null,
  ignoreDiagnostics: Boolean = false,
  inlayHints: Boolean = !ignoreDiagnostics,
  isConst: Boolean = false,
): Statement {
  return Statement {
    append(if (isConst) "const " else "var ")
    append(
      id, id.sourceSpan,
      supportTypes = types,
      diagnosticsRange = id.sourceSpan.takeIf { !ignoreDiagnostics },
      supportSemanticHighlighting = inlayHints,
      varOfDirective = ofDir,
    )
    append(" = ")
    append(initializer)
    append(";")
  }
}

internal data class LetDeclOpMapRecord(
  val opIndex: Int,
  val node: TmplAstLetDeclaration,
)
