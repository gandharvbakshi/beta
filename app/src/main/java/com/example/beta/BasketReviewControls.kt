package com.example.beta

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Button
import android.widget.RadioGroup
import android.widget.RadioButton
import android.widget.TextView
import android.widget.Toast
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.text.Editable

private fun View.dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

private fun Button.styleBasketControl() {
    val disabled = intArrayOf(-android.R.attr.state_enabled)
    val pressed = intArrayOf(android.R.attr.state_pressed)
    val focused = intArrayOf(android.R.attr.state_focused)
    val normal = intArrayOf()
    val foreground = context.getColor(R.color.beta_text_primary)
    val subdued = context.getColor(R.color.beta_text_secondary)
    fun fill(color: Int) = GradientDrawable().apply {
        setColor(context.getColor(color))
        setStroke(dp(1), subdued)
        cornerRadius = dp(18).toFloat()
    }
    isAllCaps = false
    isSingleLine = false
    maxLines = Int.MAX_VALUE
    ellipsize = null
    textSize = 16f
    minHeight = dp(48)
    minWidth = dp(48)
    setPadding(dp(12), dp(8), dp(12), dp(8))
    setTextColor(ColorStateList(arrayOf(disabled, normal), intArrayOf(subdued, foreground)))
    backgroundTintList = null
    stateListAnimator = null
    background = StateListDrawable().apply {
        addState(disabled, fill(R.color.beta_surface_alt))
        addState(pressed, fill(R.color.beta_primary_soft))
        addState(focused, fill(R.color.beta_primary_soft))
        addState(normal, fill(R.color.beta_surface))
    }
}

internal class BasketChangeField(
    val speak: (((String?) -> Unit) -> Unit),
    val itemLabel: String? = null,
    val initialText: String = "",
    val onDraft: (String) -> Unit = {},
    val submit: (String) -> Unit,
) {
    fun create(activity:Activity,current:()->Boolean,onPending:(Boolean)->Unit):View{
        val box=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL
            if (itemLabel != null) {
                // Keep automatic focus off the editor without blocking a tap to type.
                isFocusableInTouchMode = true
                descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            }
        }
        val input=EditText(activity).apply{
            id=R.id.basketChangeInstruction
            hint=if (itemLabel == null) "For example: use my usual curd instead" else "For example: the plain one"
            contentDescription=if (itemLabel == null) "Change something (optional). Describe a change to your basket."
                else "Replacement for $itemLabel. Include the quantity."
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSingleLine(false); minLines=2; maxLines=4
            setTextColor(context.getColor(R.color.beta_text_primary))
            setHintTextColor(context.getColor(R.color.beta_text_secondary))
            backgroundTintList=null
            setBackgroundResource(R.drawable.beta_input_field)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minHeight=dp(48)
            filters=arrayOf(InputFilter.LengthFilter(320)); isSaveEnabled=false
            if (initialText.isNotEmpty()) {
                setText(initialText)
                setSelection(length())
            }
            if(android.os.Build.VERSION.SDK_INT>=26)importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        box.addView(input)
        fun button(label:String)=Button(activity).apply{
            text=label;styleBasketControl()
        }
        box.addView(button(if (itemLabel == null) "Speak a change" else "Say replacement").apply {
            if (itemLabel != null) contentDescription="Say replacement for $itemLabel"
            setOnClickListener {
                if (!current()) return@setOnClickListener
                val original = text
                text = "Listening…"
                speak { spoken ->
                    if (current()) {
                        text = original
                        if (spoken.isNullOrBlank()) input.error = "I didn’t hear an item. Type it or try again."
                        else {
                            input.error = null
                            input.setText(spoken.take(320));input.setSelection(input.length())
                        }
                    }
                }
            }
        })
        val apply=button(if (itemLabel == null) "Show changes" else "Find replacement").apply {
            id=R.id.basketShowChanges
            isEnabled=!input.text.isNullOrBlank()
            if (itemLabel != null) contentDescription="Find replacement for $itemLabel"
        }
        box.addView(apply)
        if (apply.isEnabled) onPending(true)
        input.addTextChangedListener(object:TextWatcher{
            override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}
            override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){
                apply.isEnabled=!s.isNullOrBlank()
                if(current()) {
                    onPending(apply.isEnabled)
                    onDraft(s?.toString().orEmpty())
                }
            }
            override fun afterTextChanged(s:Editable?){}
        })
        apply.setOnClickListener{
            val text=input.text.toString().trim()
            if(current() && text.isNotEmpty()){apply.isEnabled=false;submit(text)}
        }
        return box
    }
}
internal class BasketReportField(val label:String,val send:(String)->Unit) {
    fun create(activity:Activity,current:()->Boolean):View {
        val box=LinearLayout(activity).apply{orientation=LinearLayout.VERTICAL}
        val button=Button(activity).apply{
            text="Give item feedback";contentDescription="Give item feedback about $label"
            styleBasketControl()
        }
        box.addView(button)
        button.setOnClickListener{
            if(!current())return@setOnClickListener
            if(box.childCount>1){box.removeViews(1,box.childCount-1);return@setOnClickListener}
            val reasons=listOf("Wrong product" to "product","Wrong brand" to "brand","Wrong pack size" to "size",
                "Wrong number of items" to "quantity","Dietary requirement" to "diet","Something else" to "other")
            val choices=RadioGroup(activity)
            for((name,code) in reasons)choices.addView(RadioButton(activity).apply{
                id=View.generateViewId();tag=code;text=name;minHeight=dp(48);minWidth=dp(48)
                isSingleLine=false;maxLines=Int.MAX_VALUE;ellipsize=null;textSize=16f
                val subdued = context.getColor(R.color.beta_text_secondary)
                setTextColor(ColorStateList(
                    arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                    intArrayOf(subdued, context.getColor(R.color.beta_text_primary))
                ))
                buttonTintList=ColorStateList(
                    arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(subdued, context.getColor(R.color.beta_primary), subdued)
                )
            })
            val submit=Button(activity).apply{
                text="Send feedback";styleBasketControl();isEnabled=false
                setOnClickListener{
                    val chosen=choices.findViewById<RadioButton>(choices.checkedRadioButtonId)?.tag as? String
                    if(current() && chosen!=null){
                        button.isEnabled=false;button.text="Feedback selected"
                        button.contentDescription="Feedback selected for $label"
                        box.removeViews(1,box.childCount-1);send(chosen)
                    }
                }
            }
            choices.setOnCheckedChangeListener{_,which->
                submit.isEnabled=which!=View.NO_ID
                if(submit.isEnabled) submit.post {
                    if(current() && submit.isAttachedToWindow && submit.isEnabled){
                        // Scroll just enough; don't move input/TalkBack focus or submit the report.
                        submit.requestRectangleOnScreen(Rect(0,0,submit.width,submit.height),true)
                    }
                }
            }
            box.addView(TextView(activity).apply{
                text=activity.getString(R.string.basket_report_explanation);textSize=16f
                setTextColor(context.getColor(R.color.beta_text_primary))
            })
            box.addView(choices);box.addView(submit)
        }
        return box
    }
}

internal fun basketRatingRow(activity:Activity,basket:String,stage:String,instance:String?=null):SwiggyStepRow {
    val subject=if(stage=="confirmed_order")"order" else "cart"
    val stored=BasketLearning.rating(activity,basket,stage,instance)
    if(stored!=null) return SwiggyStepRow("Your $subject rating",if(stored.first=="up")"👍 Yes" else "👎 No",
        badge=if(stored.second)"Sent" else "Saved for delivery")
    fun rate(v:String){BasketLearning.send(activity,BasketEvent.vote(basket,stage,v,instance),true){ok->
        activity.runOnUiThread{
            if(!activity.isDestroyed && !activity.isFinishing) Toast.makeText(activity,
                if(ok)"Thank you for rating this $subject." else "Rating not delivered yet. Beta will retry.",
                Toast.LENGTH_SHORT).show()
        }
    }}
    return SwiggyStepRow(if(stage=="confirmed_order")"Did we find the right items?" else "Did this cart look right?",
        "Optional. Your rating does not change your $subject.",
        action=SwiggyStepAction("👍 Yes"){rate("up")},secondaryAction=SwiggyStepAction("👎 No"){rate("down")},
        auxiliaryActions=true,singleAuxiliaryChoice=true)
}
