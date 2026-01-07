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

/**
 * Process an `AST` expression and convert it into a `Expression`, generating references to the
 * correct identifiers in the current scope.
 */
internal fun tcbExpression(ast: JSExpression?, tcb: Context, scope: Scope, offset: Int = 0): Expression = Expression {
  withMappingsOffset(offset) {
    TcbExpressionTranslator(tcb, scope, this).translate(ast)
  }
}

internal open class TcbExpressionTranslator(
  val tcb: Context,
  val scope: Scope,
  val result: Expression.ExpressionBuilder,
) : Angular2RecursiveVisitor() {

  open fun translate(ast: JSElement?) {
    if (ast != null) {
      ast.accept(this)
    }
    else {
      result.append("undefined")
    }
  }

  override fun visitElement(element: PsiElement) {
    if (element is LeafPsiElement) {
      val text = when (element.elementType) {
        JSTokenTypes.BACKQUOTE -> "`"
        JSTokenTypes.RBRACE -> "}"
        JSTokenTypes.LBRACE -> "{"
        JSTokenTypes.DOLLAR -> "$"
        else -> element.text
      }
      result.append(text, if (element !is PsiWhiteSpace) element.textRange else null, supportTypes = true)
    }
    else {
      result.withSourceSpan(element.textRange, supportTypes = true) {
        super.visitElement(element)
      }
    }
  }

  override fun visitJSCallExpression(node: JSCallExpression) {
    val methodExpression = node.methodExpression.let {
      var result = it
      while (result is JSParenthesizedExpression) {
        result = result.innerExpression
      }
      result
    }

    // Resolve the special `$any(expr)` syntax to insert a cast in the argument to type `any`.
    // `$any(expr)` -> `expr as any`
    if (methodExpression
          ?.asSafely<JSReferenceExpression>()
          ?.takeIf { it.qualifier == null && it.referenceName == "\$any" } != null
        && node.argumentSize == 1) {
      result.withSourceSpan(node.textRange) {
        result.append("(")
        translate(node.arguments[0])
        result.append(" as any)")
      }
    }
    else if (methodExpression
               ?.asSafely<JSReferenceExpression>()
               ?.isElvis == true
    ) {
      emitMethodSafeAccess(node, methodExpression)
    }
    else {
      super.visitJSCallExpression(node)
    }
  }

  override fun visitJSProperty(node: JSProperty) {
    if (node.isShorthanded) {
      node.name?.let {
        result.append(it).append(": ")
      }
    }
    super.visitJSProperty(node)
  }

  override fun visitJSReferenceExpression(node: JSReferenceExpression) {
    if (node.qualifier == null
        // Keep old behavior for versions <19
        || (node.qualifier is JSThisExpression && !Angular2LangUtil.isAtLeastAngularVersion(node, Angular2LangUtil.AngularVersion.V_19))) {
      if (node.referenceName == "undefined") {
        result.append("undefined", node.textRange, supportTypes = true)
        return
      }
      // Try to resolve a bound target for this expression. If no such target is available, then
      // the expression is referencing the top-level component context. In that case, `null` is
      // returned here to let it fall through resolution so it will be caught when the
      // `ImplicitReceiver` is resolved in the branch below.
      val target = this.tcb.boundTarget.getExpressionTarget(node)
      var targetExpression = target?.let { this.getTargetNodeExpression(it, node) }
      if (target is TmplAstLetDeclaration) {
        if (node.parent.let { it is JSAssignmentExpression && it.lOperand == node }) {
          // Ignore diagnostics from TS produced for writes to `@let` and re-report them using
          // our own infrastructure. We can't rely on the TS reporting, because it includes
          // the name of the auto-generated TCB variable name.
          targetExpression = Expression {
            withIgnoreMappings({
                                 append(targetExpression!!)
                               })
          }
          this.tcb.oobRecorder.illegalWriteToLetDeclaration(this.tcb.id, node, target)
        }
        else if (!this.isValidLetDeclarationAccess(target, node)) {
          this.tcb.oobRecorder.letUsedBeforeDefinition(this.tcb.id, node, target)
          // Cast the expression to `any` so we don't produce additional diagnostics.
          // We don't use `markIgnoreForDiagnostics` here, because it won't prevent duplicate
          // diagnostics for nested accesses in cases like `@let value = value.foo.bar.baz`.
          targetExpression = Expression {
            append("(")
            append(targetExpression!!)
            append(" as any)")
          }
        }
      }
      if (targetExpression == null) {
        // AST instances representing variables and references look very similar to property reads
        // or method calls from the component context: both have the shape
        // PropertyRead(ImplicitReceiver, 'propName') or Call(ImplicitReceiver, 'methodName').
        //
        // `translate` will first try to `resolve` the outer PropertyRead/Call. If this works,
        // it's because the `BoundTarget` found an expression target for the whole expression, and
        // therefore `translate` will never attempt to `resolve` the ImplicitReceiver of that
        // PropertyRead/Call.
        //
        // Therefore if `resolve` is called on an `ImplicitReceiver`, it's because no outer
        // PropertyRead/Call resolved to a variable or reference, and therefore this is a
        // property read or method call on the component context itself.

        if (node.qualifier == null) {
          result.withSourceSpan(node.textRange, supportTypes = true) {
            result.append("this.")
            result.append(node.text, node.textRange)
          }
        }
        else {
          result.append(node.text, node.textRange, supportTypes = true)
        }
      }
      else {
        result.append(targetExpression)
      }
    }
    else {
      // The form of safe property reads depends on whether strictness is in use.
      if (node.isElvis) {
        emitSafeAccess(node, node.qualifier!!, node.referenceNameElement)
      }
      else {
        super.visitJSReferenceExpression(node)
      }
    }
  }

  private fun emitSafeAccess(node: PsiElement, qualifier: JSExpression, referenceName: PsiElement?) {
    result.withSourceSpan(node.textRange, supportTypes = true) {
      if (tcb.env.config.strictSafeNavigationTypes) {
        // Basically, the return here is either the type of the complete expression with a null-safe
        // property read, or `undefined`. So a ternary is used to create an "or" type:
        // "a?.b" becomes (0 as any ? a!.b : undefined)
        // The type of this expression is (typeof a!.b) | undefined, which is exactly as desired.
        append("($ANY_EXPRESSION ? (")
        qualifier.accept(this@TcbExpressionTranslator)
        append(")!.")
        referenceName?.accept(this@TcbExpressionTranslator)
        ?: append("_error_")
        append(" : undefined)")
      }
      else if (VeSafeLhsInferenceBugDetector().veWillInferAnyFor(node)) {
        // Emulate a View Engine bug where 'any' is inferred for the left-hand side of the safe
        // navigation operation. With this bug, the type of the left-hand side is regarded as any.
        // Therefore, the left-hand side only needs repeating in the output (to validate it), and then
        // 'any' is used for the rest of the expression. This is done using a comma operator:
        // "a?.b" becomes (a as any).b, which will of course have type 'any'.
        append("((")
        qualifier.accept(this@TcbExpressionTranslator)
        append(") as any).")
        referenceName?.accept(this@TcbExpressionTranslator)
        ?: append("_error_")
      }
      else {
        // The View Engine bug isn't active, so check the entire type of the expression, but the final
        // result is still inferred as `any`.
        // "a?.b" becomes (a!.b as any)
        append("((")
        qualifier.accept(this@TcbExpressionTranslator)
        append(")!.")
        referenceName?.accept(this@TcbExpressionTranslator)
        ?: append("_error_")
        append(" as any)")
      }
    }
  }

  private fun emitMethodSafeAccess(node: JSCallExpression, methodExpression: JSExpression) {
    result.withSourceSpan(node.textRange, supportTypes = true) {
      if (tcb.env.config.strictSafeNavigationTypes) {
        // Basically, the return here is either the type of the complete expression with a null-safe
        // property read, or `undefined`. So a ternary is used to create an "or" type:
        // "a?.b" becomes (0 as any ? a!.b : undefined)
        // The type of this expression is (typeof a!.b) | undefined, which is exactly as desired.
        append("($ANY_EXPRESSION ? ")
        withSourceSpan(methodExpression.textRange, supportTypes = true) {
          append("(")
          methodExpression.accept(this@TcbExpressionTranslator)
          removeMappings(methodExpression.textRange)
          append(")!")
        }
        node.argumentList?.accept(this@TcbExpressionTranslator) ?: run { append("()") }
        append(" : undefined)")
      }
      else if (VeSafeLhsInferenceBugDetector().veWillInferAnyFor(node)) {
        // Emulate a View Engine bug where 'any' is inferred for the left-hand side of the safe
        // navigation operation. With this bug, the type of the left-hand side is regarded as any.
        // Therefore, the left-hand side only needs repeating in the output (to validate it), and then
        // 'any' is used for the rest of the expression. This is done using a comma operator:
        // "a?.b" becomes (a as any).b, which will of course have type 'any'.
        withSourceSpan(methodExpression.textRange, supportTypes = true) {
          append("((")
          methodExpression.accept(this@TcbExpressionTranslator)
          removeMappings(methodExpression.textRange)
          append(") as any)")
        }
        node.argumentList?.accept(this@TcbExpressionTranslator) ?: run { append("()") }
      }
      else {
        // The View Engine bug isn't active, so check the entire type of the expression, but the final
        // result is still inferred as `any`.
        // "a?.b" becomes (a!.b as any)
        append("(")
        withSourceSpan(methodExpression.textRange, supportTypes = true) {
          append("(")
          methodExpression.accept(this@TcbExpressionTranslator)
          removeMappings(methodExpression.textRange)
          append(")!")
        }
        node.argumentList?.accept(this@TcbExpressionTranslator) ?: run { append("()") }
        append("as any)")
      }
    }
  }

  override fun visitAngular2PipeExpression(pipe: Angular2PipeExpression) {
    val arguments = pipe.arguments
    val pipeName = pipe.methodExpression?.asSafely<Angular2PipeReferenceExpression>()?.referenceName
    val pipeInfo = tcb.getPipeByName(pipeName)
    val pipeCall: Expression
    if (pipeInfo == null) {
      // No pipe by that name exists in scope. Record this as an error.
      tcb.oobRecorder.missingPipe(pipeName, pipe)

      // Use an 'any' value to at least allow the rest in the expression to be checked.
      pipeCall = Expression("($ANY_EXPRESSION)")
    }
    else if (pipeInfo.isExplicitlyDeferred &&
             tcb.boundTarget.getEagerlyUsedPipes().contains(pipeName)) {
      // This pipe was defer-loaded (included into `@Component.deferredImports`),
      // but was used outside of a `@defer` block, which is the error.
      tcb.oobRecorder.deferredPipeUsedEagerly(this.tcb.id, pipe)

      // Use an 'any' value to at least allow the rest of the expression to be checked.
      pipeCall = Expression("($ANY_EXPRESSION)")
    }
    else {
      // Use a variable declared as the pipe's type.
      pipeCall = tcb.env.pipeInst(pipeInfo)
    }
    result.withSourceSpan(pipe.textRange, supportTypes = true) {
      if (!tcb.env.config.checkTypeOfPipes) {
        result.append("(")
      }
      result.append(pipeCall)
      result.append(".")
      result.append("transform", pipe.methodExpression?.textRange, supportTypes = true)
      if (!tcb.env.config.checkTypeOfPipes) {
        result.append(" as any)")
      }
      result.append("(")
      arguments.forEachIndexed { index, it ->
        if (index > 0) {
          result.append(", ")
        }
        it.accept(this@TcbExpressionTranslator)
      }
      result.append(")")
    }
  }

  override fun visitJSArrayLiteralExpression(node: JSArrayLiteralExpression) {
    if (!tcb.env.config.strictLiteralTypes) {
      result.append("(")
    }
    super.visitJSArrayLiteralExpression(node)
    if (node.lastChild.elementType != JSTokenTypes.RBRACKET) {
      result.append("]")
    }
    if (!tcb.env.config.strictLiteralTypes) {
      result.append(" as any)")
    }
  }

  override fun visitJSObjectLiteralExpression(node: JSObjectLiteralExpression) {
    if (!tcb.env.config.strictLiteralTypes) {
      result.append("(")
    }
    super.visitJSObjectLiteralExpression(node)
    if (node.lastChild.elementType != JSTokenTypes.RBRACE) {
      result.append("}")
    }
    if (!tcb.env.config.strictLiteralTypes) {
      result.append(" as any)")
    }
  }

  override fun visitJSLiteralExpression(node: JSLiteralExpression) {
    if (node.isStringLiteral) {
      val text = node.text
      val textRange = node.textRange
      if ((text.startsWith("\\\"") && text.endsWith("\\\""))
          || (text.startsWith("\\'") && text.endsWith("\\'"))) {
        result.withSourceSpan(node.textRange, supportTypes = true) {
          result.append("\"")
          result.append(text.substring(2, text.length - 2), TextRange(textRange.startOffset + 2, textRange.endOffset - 2),
                        supportTypes = true)
          result.append("\"")
        }
      }
      else {
        result.append(text, textRange, supportTypes = true)
      }
    }
    else super.visitJSLiteralExpression(node)
  }

  override fun visitErrorElement(element: PsiErrorElement) {
    if (element.parent is JSStringTemplateExpression
        && isErrorElementMissingRBraceOrBackquote(element)
        && element.siblings(forward = false, withSelf = false).none { it is PsiErrorElement && isErrorElementMissingRBraceOrBackquote(it) }
    ) {
      result.append("}")
    }
    super.visitErrorElement(element)
  }

  private fun isErrorElementMissingRBraceOrBackquote(element: PsiErrorElement): Boolean =
    element.errorDescription == JavaScriptParserBundle.message("javascript.parser.message.expected.rbrace") ||
    element.errorDescription == JavaScriptParserBundle.message("javascript.parser.message.missing.back.quote")

  private fun getTargetNodeExpression(targetNode: TemplateEntity, expressionNode: JSReferenceExpression): Expression {
    val identifier = this.scope.resolve(targetNode)
    return Expression {
      append(identifier, expressionNode.textRange, supportTypes = true)
    }
  }

  open fun isValidLetDeclarationAccess(target: TmplAstLetDeclaration, ast: PsiElement): Boolean {
    val targetStart = target.sourceSpan.startOffset
    val targetEnd = target.sourceSpan.endOffset
    val astStart = ast.startOffset

    // We only flag local references that occur before the declaration, because embedded views
    // are updated before the child views. In practice this means that something like
    // `<ng-template [ngIf]="true">{{value}}</ng-template> @let value = 1;` is valid.
    return (targetStart < astStart && astStart > targetEnd) || !this.scope.isLocal(target)
  }
}

internal class TcbForLoopTrackTranslator(
  tcb: Context,
  scope: Scope,
  private val block: TmplAstForLoopBlock,
  result: Expression.ExpressionBuilder,
) : TcbExpressionTranslator(tcb, scope, result) {

  private val allowedVariables: Set<TmplAstVariable> =
    sequenceOfNotNull(block.item).plus(block.contextVariables.get("\$index").map { it.first }).toSet()

  override fun visitJSReferenceExpression(node: JSReferenceExpression) {
    if (node.qualifier == null) {
      val target = this.tcb.boundTarget.getExpressionTarget(node)
      // Tracking expressions are only allowed to read the `$index`,
      // the item and properties off the component instance.
      if (target != null &&
          (target !is TmplAstVariable || !this.allowedVariables.contains(target))
      ) {
        this.tcb.oobRecorder.illegalForLoopTrackAccess(this.block, node)
      }
    }
    super.visitJSReferenceExpression(node)
  }

}

private const val EVENT_PARAMETER = Angular2StandardSymbolsScopesProvider.`$EVENT`

internal enum class EventParamType {
  /* Generates code to infer the type of `$event` based on how the listener is registered. */
  Infer,

  /* Declares the type of the `$event` parameter as `any`. */
  Any,
}

/**
 * Creates an arrow function to be used as handler function for event bindings. The handler
 * function has a single parameter `$event` and the bound event's handler `AST` represented as a
 * TypeScript expression as its body.
 *
 * When `eventType` is set to `Infer`, the `$event` parameter will not have an explicit type. This
 * allows for the created handler function to have its `$event` parameter's type inferred based on
 * how it's used, to enable strict type checking of event bindings. When set to `Any`, the `$event`
 * parameter will have an explicit `any` type, effectively disabling strict type checking of event
 * bindings. Alternatively, an explicit type can be passed for the `$event` parameter.
 */
internal fun tcbCreateEventHandler(
  event: TmplAstBoundEvent, tcb: Context, scope: Scope,
  eventType: `EventParamType|JSType`,
): Expression {
  val handlers = event.handler.map { handler ->
    tcbEventHandlerExpression(handler, event.handlerMappingOffset, tcb, scope)
  }

  // Obtain all guards that have been applied to the scope and its parents, as they have to be
  // repeated within the handler function for their narrowing to be in effect within the handler.
  val guards = scope.guards()

  return Expression {
    append("(").append(EVENT_PARAMETER)
    if (eventType == EventParamType.Infer) {
      // do nothing
    }
    else if (eventType == EventParamType.Any) {
      append(": any")
    }
    else {
      append(": ")
      if (eventType is Expression)
        append(eventType)
      else
        append(tcb.env.referenceType(eventType as JSType))
    }
    append("): any => ")

    codeBlock {
      if (guards != null) {
        appendStatement {
          // Wrap the body in an `if` statement containing all guards that have to be applied.
          append("if (")
          append(guards)
          append(")")
          codeBlock {
            handlers.forEach {
              appendStatement {
                append(it).append(";")
              }
            }
          }
        }
      }
      else {
        handlers.forEach {
          appendStatement {
            append(it).append(";")
          }
        }
      }
    }
  }
    // Make sure that expression is mapped only once
    .applyIf(event.type == ParsedEventType.TwoWay || !tcb.markAttributeExpressionAsTranspiled(event)) {
      Expression { withIgnoreMappings({ append(this@applyIf) }) }
    }
}

/**
 * Similar to `tcbExpression`, this function converts the provided `AST` expression into a
 * `Expression`, with special handling of the `$event` variable that can be used within event
 * bindings.
 */
internal fun tcbEventHandlerExpression(ast: JSElement?, offset: Int, tcb: Context, scope: Scope): Expression = Expression {
  withMappingsOffset(offset) {
    TcbEventHandlerTranslator(tcb, scope, this).translate(ast)
  }
}


internal fun checkSplitTwoWayBinding(inputName: String, output: TmplAstBoundEvent, inputs: Map<String, TmplAstBoundAttribute>, tcb: Context): Boolean {
  val input = inputs[inputName]
  if (input == null || input.sourceSpan != output.sourceSpan) {
    return false
  }
  // Input consumer should be a directive because it"s claimed
  val inputConsumer = tcb.boundTarget.getConsumerOfBinding(input) as? TmplDirectiveMetadata
                      ?: return false
  val outputConsumer = tcb.boundTarget.getConsumerOfBinding(output)
  if (outputConsumer == null || outputConsumer is TmplAstTemplate) {
    return false
  }
  if (outputConsumer is TmplAstElement) {
    tcb.oobRecorder.splitTwoWayBinding(
      tcb.id, input, output, inputConsumer, outputConsumer)
    return true
  }
  else if (outputConsumer != inputConsumer) {
    tcb.oobRecorder.splitTwoWayBinding(
      tcb.id, input, output, inputConsumer, outputConsumer)
    return true
  }
  return false
}

private class TcbEventHandlerTranslator(tcb: Context, scope: Scope, result: Expression.ExpressionBuilder)
  : TcbExpressionTranslator(tcb, scope, result) {


  override fun visitJSReferenceExpression(node: JSReferenceExpression) {
    // Recognize a property read on the implicit receiver corresponding with the event parameter
    // that is available in event bindings. Since this variable is a parameter of the handler
    // function that the converted expression becomes a child of, just create a reference to the
    // parameter by its name.
    if (node.qualifier == null && node.referenceName == EVENT_PARAMETER) {
      result.append(Expression(EVENT_PARAMETER, node.textRange, types = true))
    }
    else {
      super.visitJSReferenceExpression(node)
    }
  }

  override fun isValidLetDeclarationAccess(target: TmplAstLetDeclaration, ast: PsiElement): Boolean {
    // Event listeners are allowed to read `@let` declarations before
    // they're declared since the callback won't be executed immediately.
    return true
  }

}
