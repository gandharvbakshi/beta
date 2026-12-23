package com.example.beta

import android.app.Activity
import android.graphics.Rect
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Button
import android.widget.RadioGroup
import android.widget.RadioButton
import android.widget.Toast
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.text.Editable

internal class BasketChangeField(val speak:(((String?)->Unit)->Unit),val submit:(String)->Unit){
    fun create(activity:Activity,current:()->Boolean,onPending:(Boolean)->Unit):View{
        val box=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        val input=EditText(activity).apply{
            id=R.id.basketChangeInstruction
            hint="For example: use my usual curd instead"
            contentDescription="Change something (optional). Describe a change to your basket."
            setSingleLine(false); minLines=2; maxLines=4
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters=arrayOf(InputFilter.LengthFilter(320)); isSaveEnabled=false
            if(android.os.Build.VERSION.SDK_INT>=26)importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        box.addView(input)
        fun button(label:String)=Button(activity).apply{
            text=label;isAllCaps=false;minHeight=(48*resources.displayMetrics.density).toInt()
            setBackgroundResource(R.drawable.beta_btn_secondary)
        }
        box.addView(button("Speak a change").apply{setOnClickListener {
            if(current())speak { spoken-> if(current() && !spoken.isNullOrBlank()){
                input.setText(spoken.take(320));input.setSelection(input.length())
            } }
        }})
        val apply=button("Show changes").apply { id=R.id.basketShowChanges;isEnabled=false }
        box.addView(apply)
        input.addTextChangedListener(object:TextWatcher{
            override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}
            override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){
                apply.isEnabled=!s.isNullOrBlank();if(current())onPending(apply.isEnabled)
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
            text="Wrong item? Tell us";contentDescription="Wrong item? Tell us about $label"
            isAllCaps=false;minHeight=(48*resources.displayMetrics.density).toInt();setBackgroundResource(R.drawable.beta_btn_secondary)
        }
        box.addView(button)
        button.setOnClickListener{
            if(!current())return@setOnClickListener
            if(box.childCount>1){box.removeViews(1,box.childCount-1);return@setOnClickListener}
            val reasons=listOf("Wrong product" to "product","Wrong brand" to "brand","Wrong pack size" to "size",
                "Wrong number of items" to "quantity","Dietary requirement" to "diet","Something else" to "other")
            val choices=RadioGroup(activity)
            for((name,code) in reasons)choices.addView(RadioButton(activity).apply{
                id=View.generateViewId();tag=code;text=name;minHeight=button.minHeight
            })
            val submit=Button(activity).apply{
                text="Send";isAllCaps=false;isEnabled=false;minHeight=button.minHeight;setBackgroundResource(R.drawable.beta_btn_secondary)
                setOnClickListener{
                    val chosen=choices.findViewById<RadioButton>(choices.checkedRadioButtonId)?.tag as? String
                    if(current() && chosen!=null){
                        button.isEnabled=false;button.text="Report selected";box.removeViews(1,box.childCount-1);send(chosen)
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
            box.addView(android.widget.TextView(activity).apply{text=activity.getString(R.string.basket_report_explanation);textSize=16f})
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
