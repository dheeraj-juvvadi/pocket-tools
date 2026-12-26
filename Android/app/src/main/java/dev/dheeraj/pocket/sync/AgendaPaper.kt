package dev.dheeraj.pocket.sync

import android.animation.ValueAnimator
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Assignment
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dheeraj.pocket.ui.QuickOut
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.launch

/** A date-only deadline must never move across cells because of a UTC conversion. */
internal class ReadyMonth(val month: YearMonth,items: List<ReadyCard>) {
    val start = month.atDay(1)
    val first = start.minusDays(start.dayOfWeek.value-1L)
    val weeks = maxOf(5,(month.lengthOfMonth()+start.dayOfWeek.value+5)/7)
    val events = items.mapNotNull { row ->
        if (row.dueDate.isBlank()) null else runCatching { LocalDate.parse(row.dueDate) }.getOrNull()
            ?.takeIf { YearMonth.from(it)==month }?.let { it to row }
    }.groupBy({ it.first },{ it.second })
    val count = events.values.sumOf { it.size }
    val title = month.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
}

internal data class Fold(val edge: Float, val rise: Float, val pitch: Float, val spread: Float) {
    companion object {
        // Fractional coordinates relative to the height of the page. The leading
        // edge moves independently of the arc as the sheet slips behind the wire.
        private val keys = arrayOf(
            floatArrayOf(0f, 1.01f,0f,0f,0f),
            floatArrayOf(.14f,.90f,.018f,.070f,.016f),
            floatArrayOf(.28f,.60f,.085f,.074f,.040f),
            floatArrayOf(.43f,.35f,.25f,.065f,.052f),
            floatArrayOf(.57f,.20f,.435f,.046f,.044f),
            floatArrayOf(.71f,.085f,.55f,.025f,.032f),
            floatArrayOf(.84f,.012f,.37f,.015f,.012f),
            floatArrayOf(1f,0f,0f,0f,0f),
        )
        fun at(progress: Float): Fold {
            val p=progress.coerceIn(0f,1f)
            val right=keys.indexOfFirst { it[0]>=p }.coerceAtLeast(1)
            val left=right-1
            val t=(p-keys[left][0])/(keys[right][0]-keys[left][0])
            // Cubic interpolation avoids speed changes between measured poses.
            fun value(k: Int): Float {
                val a=keys[maxOf(0,left-1)][k]
                val b=keys[left][k]
                val c=keys[right][k]
                val d=keys[minOf(keys.lastIndex,right+1)][k]
                return b+.5f*t*((c-a)+t*(2*a-5*b+4*c-d+t*(3*b-a-3*c+d)))
            }
            return Fold(value(1).coerceIn(0f,1.01f),value(2).coerceAtLeast(0f),
                value(3).coerceAtLeast(0f),value(4).coerceAtLeast(0f))
        }
    }
}

private val PaperCorner = RoundedCornerShape(20.dp)

private fun DrawScope.rings(dark: Boolean) {
    val r=3.8.dp.toPx()
    val stride=(size.width-70.dp.toPx())/10
    val top=-7.5.dp.toPx()
    val y=9.dp.toPx()
    for (i in 0..10) {
        val x=size.width/2f+(i-5)*stride
        drawCircle(if (dark) Color(0xff56565a) else Color.White,r+1.dp.toPx(),Offset(x,y+1.5f))
        drawCircle(if (dark) Color.Black else Color(0xff79797b),r,Offset(x,y))
        drawRoundRect(Color.Black.copy(.13f),Offset(x-r*.46f,top+2),Size(r*1.48f,y-top+2),CornerRadius(r))
        drawRoundRect(Brush.horizontalGradient(listOf(Color(0xff727276),Color(0xffd8d8d9),
            Color(0xfffafafa),Color(0xffa6a7aa),Color(0xff555558)),x-r*.72f,x+r*.72f),
            Offset(x-r*.72f,top),Size(r*1.44f,y-top),CornerRadius(r))
        drawRoundRect(Brush.verticalGradient(listOf(Color.White.copy(.62f),Color.Transparent,Color.Black.copy(.18f)),
            top,y),Offset(x-r*.72f,top),Size(r*1.44f,y-top),CornerRadius(r))
    }
}

private fun DrawScope.curl(fold: Fold,paper: Color,dark: Boolean) {
    if (fold.rise<=.0001f) return
    val w=size.width
    val left=fold.edge*size.height
    val right=left-fold.pitch*size.height
    val lift=fold.rise*size.height
    val spread=fold.spread*w
    val top=left-lift
    val arc=minOf(lift*.35f,16.dp.toPx())
    val shade=if (dark) Color.Black.copy(.65f) else Color.Black.copy(.18f)
    val shadow=30.dp.toPx()*(fold.rise*3.5f).coerceIn(.18f,1f)
    val bottom=Path().apply {
        moveTo(-spread,left-1f)
        quadraticTo(w*.48f,(left+right)*.5f-arc*.25f,w+spread*.38f,right-1)
        lineTo(w+spread*.23f,right+shadow)
        lineTo(-spread*.6f,left+shadow)
        close()
    }
    drawPath(bottom,Brush.verticalGradient(listOf(shade,Color.Transparent),right,left+shadow))
    val back=Path().apply {
        moveTo(-spread*.67f,left)
        quadraticTo(-spread*1.22f,top+lift*.45f,-spread*.90f,top+arc*.7f)
        quadraticTo(-spread*.88f,top,arc-spread*.78f,top)
        lineTo(w+spread*.20f-arc,right-lift)
        quadraticTo(w+spread*.29f,right-lift,w+spread*.35f,right-lift+arc)
        quadraticTo(w+spread*.65f,right-lift*.35f,w+spread*.30f,right)
        quadraticTo(w*.46f,(left+right)*.5f-arc*.18f,-spread*.67f,left)
        close()
    }
    val face=if (dark) Color(0xff39393c) else paper
    val rim=lerp(face,Color.Black,if (dark) .54f else .25f)
    drawPath(back,Brush.linearGradient(colorStops=arrayOf(
        0f to lerp(face,Color.Black,.08f),.08f to face,.28f to lerp(face,Color.White,.045f),
        .72f to lerp(face,rim,.35f),.975f to rim,1f to face),
        start=Offset(w*.5f,(left+right)/2f-lift),end=Offset(w*.5f+(left-right)*lift/w,(left+right)/2f)))
}

@Composable
private fun CountRoll(value: Int,caption: String) {
    val t=MaterialTheme.typography
    val c=MaterialTheme.colorScheme
    Column(Modifier.clearAndSetSemantics { contentDescription="$value $caption" },
        horizontalAlignment=Alignment.CenterHorizontally) {
        Row(Modifier.animateContentSize(tween(210,easing=QuickOut)),verticalAlignment=Alignment.CenterVertically) {
            value.toString().forEachIndexed { index,digit ->
                AnimatedContent(digit,transitionSpec={
                    val direction=if (targetState>initialState) 1 else -1
                    val shift=tween<androidx.compose.ui.unit.IntOffset>(258,delayMillis=index*35,easing=QuickOut)
                    (slideInVertically(shift) { it*direction }+fadeIn(tween(180))) togetherWith
                        (slideOutVertically(shift) { -it*direction }+fadeOut(tween(160)))
                },modifier=Modifier.clipToBounds(),label="Requests") { number ->
                    Text(number.toString(),style=t.displayMedium.copy(fontFeatureSettings="tnum",
                        fontSize=46.sp,letterSpacing=(-1.4).sp),maxLines=1)
                }
            }
        }
        Crossfade(caption,animationSpec=tween(170),label="Month summary") { line ->
            Text(line,style=t.bodyMedium,color=c.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
        }
    }
}

@Composable internal fun ReadyStamp(request: ReadyCard, small: Boolean=false,modifier: Modifier=Modifier) {
    val need = request.needs.firstOrNull { it.kind.wire==request.primary } ?: request.needs.firstOrNull()
    val symbol = when {
        request.primary=="form" || request.form.isNotEmpty() && need==null -> Icons.AutoMirrored.Outlined.Assignment
        need?.kind==FileKind.Photo -> Icons.Outlined.Portrait
        need?.kind==FileKind.Resume -> Icons.Outlined.Description
        need?.kind==FileKind.Transcript || need?.kind==FileKind.Student -> Icons.Outlined.School
        need?.kind==FileKind.Signature -> Icons.Outlined.Draw
        need?.kind==FileKind.Identity -> Icons.Outlined.Badge
        request.sources.firstOrNull()=="Gmail" -> Icons.Outlined.MailOutline
        else -> Icons.Outlined.ChatBubbleOutline
    }
    val color = when {
        need?.kind==FileKind.Photo -> Color(0xffc55224)
        request.primary=="form" || request.form.isNotEmpty() && need==null -> Color(0xff6751ac)
        need?.kind==FileKind.Resume -> Color(0xff2d63cb)
        need?.kind==FileKind.Transcript || need?.kind==FileKind.Student -> Color(0xff126e77)
        request.sources.firstOrNull()=="WhatsApp" -> Color(0xff2d795e)
        else -> Color(0xffa64634)
    }
    val corner=RoundedCornerShape(if (small) 8.dp else 11.dp)
    Box(modifier.size(if (small) 27.dp else 37.dp)
        .then(if(small) Modifier.shadow(1.5.dp,corner) else Modifier).background(color,corner),
        contentAlignment=Alignment.Center) { Icon(symbol,null,Modifier.size(if (small) 18.dp else 23.dp),Color.White) }
}

@Composable
internal fun AgendaPaper(items: List<ReadyCard>,today: LocalDate,selected: LocalDate?,onSelect: (LocalDate?)->Unit,
                         modifier: Modifier=Modifier) {
    val c=MaterialTheme.colorScheme
    val t=MaterialTheme.typography
    val dark=c.background.luminance()<.45f
    val paper=if (dark) Color(0xff1e1e21) else Color.White
    val shadow=if (dark) Color(0xff343438) else Color(0xffe4e4e5)
    val zone=YearMonth.from(today)
    var current by rememberSaveable(zone.toString()) { mutableStateOf(zone.toString()) }
    val page=remember(current,items) { ReadyMonth(YearMonth.parse(current),items) }
    var upcoming by remember { mutableStateOf<ReadyMonth?>(null) }
    val transition=remember { Animatable(0f) }
    val job=rememberCoroutineScope()
    val feedback=LocalHapticFeedback.current
    val density=LocalDensity.current
    fun turn(target: YearMonth) {
        if (upcoming!=null) return
        onSelect(null)
        feedback.performHapticFeedback(HapticFeedbackType.SegmentTick)
        if (!ValueAnimator.areAnimatorsEnabled() || target==page.month) {
            current=target.toString()
            return
        }
        upcoming=ReadyMonth(target,items)
        job.launch {
            try {
                transition.snapTo(0f)
                transition.animateTo(1f,tween(760,easing=LinearEasing))
                current=target.toString()
            } finally { upcoming=null }
        }
    }
    val future=upcoming
    val reverse=future!=null && future.month<page.month
    val behind=if (reverse) page else future ?: page
    val top=if (reverse) future else if (future!=null) page else null
    fun fraction()=if (reverse) 1f-transition.value else transition.value
    val label=if (page.month==zone) "Due this month" else "Due in "+page.title
    Column(modifier.widthIn(max=440.dp).fillMaxWidth().testTag("ready-calendar"),horizontalAlignment=Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().heightIn(min=87.dp),contentAlignment=Alignment.Center) {
            CountRoll(page.count,label)
            if (page.month!=zone || selected!=null) {
                TextButton({ turn(zone) },Modifier.align(Alignment.CenterStart)) { Text("Today",style=t.labelMedium) }
            }
        }
        Spacer(Modifier.height(22.dp))
        BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom=9.dp)) {
            val rows=maxOf(page.weeks,future?.weeks ?: 0)
            val rowHeight=(maxWidth*.128f).coerceIn(38.dp,49.dp)
            val safeHeight=maxOf((22f*density.fontScale).dp,rowHeight)
            val sheetHeight=82.dp + safeHeight*rows
            val leaf=Modifier.fillMaxWidth().height(sheetHeight)
            Box(leaf.offset(y=7.dp).background(shadow.copy(alpha=.4f),PaperCorner))
            Box(leaf.offset(y=4.dp).shadow(5.dp,PaperCorner).background(shadow,PaperCorner))
            Box(leaf.offset(y=2.dp).background(lerp(paper,shadow,.33f),PaperCorner)
                .border(.5.dp,shadow,PaperCorner))
            Box(leaf.pointerInput(page.month) {
                var distance=0f
                detectHorizontalDragGestures(onDragStart={ distance=0f },onDragCancel={ distance=0f },onDragEnd={
                    if (abs(distance)>48.dp.toPx()) turn(page.month.plusMonths(if (distance<0) 1L else -1L))
                }) { _,delta -> distance+=delta }
            }) {
                @Composable fun Face(data: ReadyMonth,overlay: Boolean) {
                    val front=Modifier.fillMaxSize().background(paper,PaperCorner)
                        .border(.75.dp,if (dark) Color.White.copy(.1f) else Color.Black.copy(.08f),PaperCorner)
                    AgendaFace(data,today,selected,onSelect,{ turn(it) },if (!overlay) front
                        else Modifier.clearAndSetSemantics { }.drawWithContent {
                            val pose=Fold.at(fraction())
                            val y=size.height*pose.edge
                            val slope=size.height*pose.pitch
                            val mask=Path().apply {
                                moveTo(0f,0f);lineTo(size.width,0f);lineTo(size.width,y-slope)
                                quadraticTo(size.width*.5f,y-slope*.6f,0f,y);close()
                            }
                            clipPath(mask) { this@drawWithContent.drawContent() }
                        }.then(front))
                }
                Face(behind,false)
                if (top!=null) Face(top,true)
                Canvas(Modifier.matchParentSize()) {
                    if (top==null) rings(dark) else {
                        val pose=Fold.at(fraction())
                        if (fraction()>=.79f) { curl(pose,paper,dark);rings(dark) }
                        else { rings(dark);curl(pose,paper,dark) }
                    }
                }
            }
        }
    }
}

@Composable
private fun AgendaFace(page: ReadyMonth,today: LocalDate,selected: LocalDate?,onSelect: (LocalDate?)->Unit,
                       turn: (YearMonth)->Unit,modifier: Modifier) {
    val t=MaterialTheme.typography
    val c=MaterialTheme.colorScheme
    val tick=LocalHapticFeedback.current
    Column(modifier.padding(start=10.dp,end=10.dp,top=10.dp,bottom=9.dp)) {
        Row(Modifier.height(43.dp).padding(start=9.dp),verticalAlignment=Alignment.CenterVertically) {
            Text(page.title,style=t.titleMedium.copy(fontSize=18.sp),maxLines=1,overflow=TextOverflow.Ellipsis)
            Spacer(Modifier.width(5.dp))
            Text(page.month.year.toString(),style=t.bodyLarge,color=c.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            IconButton({ turn(page.month.minusMonths(1)) },Modifier.size(42.dp)) {
                Icon(Icons.Outlined.ChevronLeft,"Previous month",Modifier.size(21.dp),c.onSurfaceVariant)
            }
            IconButton({ turn(page.month.plusMonths(1)) },Modifier.size(42.dp)) {
                Icon(Icons.Outlined.ChevronRight,"Next month",Modifier.size(21.dp),c.onSurfaceVariant)
            }
        }
        Row(Modifier.fillMaxWidth().height(20.dp)) {
            for (name in listOf("Mon","Tue","Wed","Thu","Fri","Sat","Sun")) {
                Box(Modifier.weight(1f),contentAlignment=Alignment.Center) {
                    Text(name,style=t.bodySmall,color=c.onSurfaceVariant,maxLines=1)
                }
            }
        }
        repeat(page.weeks) { line ->
            Row(Modifier.fillMaxWidth().weight(1f)) {
                repeat(7) { index ->
                    val day=page.first.plusDays((7*line+index).toLong())
                    val local=day.month==page.month.month
                    val marked=selected==day
                    val events=page.events[day].orEmpty()
                    val count=events.size
                    val stamp=events.firstOrNull()
                    val dateText=remember(day) { day.format(DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy",Locale.ENGLISH)) }
                    val info=when (count) {
                        0 -> if (local) "No deadlines" else ""
                        1 -> "1 request due"
                        else -> "$count requests due"
                    }
                    Box(Modifier.weight(1f).fillMaxHeight().semantics(mergeDescendants=true) {
                        contentDescription=listOf(dateText,info).filter(String::isNotEmpty).joinToString(", ")
                        this.selected=marked
                    }.then(if (local) Modifier.clip(CircleShape).clickable(role=Role.Button) {
                        tick.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        onSelect(if (marked) null else day)
                    } else Modifier),contentAlignment=Alignment.Center) {
                        val focus=if (marked) c.primary else if (day==today) c.onSurface else Color.Transparent
                        if (stamp==null) {
                            Box(Modifier.size(30.dp).background(focus,CircleShape),contentAlignment=Alignment.Center) {
                                Text(day.dayOfMonth.toString(),style=t.bodyMedium.copy(fontWeight=FontWeight.Medium),
                                    color=when {
                                        marked -> c.onPrimary
                                        day==today -> c.background
                                        local -> c.onSurface
                                        else -> c.onSurfaceVariant.copy(alpha=.41f)
                                    })
                            }
                        } else {
                            Box(Modifier.size(37.dp).then(if (marked || day==today)
                                Modifier.border(1.5.dp,focus,CircleShape) else Modifier),contentAlignment=Alignment.Center) {
                                ReadyStamp(stamp,true,Modifier.rotate(if ((index+line)%2==0) -7f else 6f))
                                Text(day.dayOfMonth.toString(),Modifier.align(Alignment.BottomEnd)
                                    .background(c.surface,CircleShape).padding(horizontal=3.dp),
                                    style=t.labelSmall.copy(fontSize=10.sp,lineHeight=13.sp),color=c.onSurface)
                            }
                        }
                    }
                }
            }
        }
    }
}
