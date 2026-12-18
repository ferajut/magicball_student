package com.example.magicball_student

import android.app.AlertDialog
import android.content.Context
import android.graphics.*
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.CheckBox
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

class GameView(context: Context, attrs: AttributeSet?) :
    SurfaceView(context, attrs), SensorEventListener, Runnable {

    private companion object {
        const val BALL_RADIUS = 40f
        const val TARGET_RADIUS = 30f
        val GOLD = 0xFFFFCB45.toInt()
    }

    private enum class Level(val title: String, val count: Int, val sensitivity: Float) {
        EASY("Лёгкий", 5, 0.3f),
        NORMAL("Средний", 8, 0.4f),
        HARD("Сложный", 12, 0.5f)
    }

    private enum class State { MENU, PLAYING, PAUSED, WON }
    private data class Tilt(val x: Float, val y: Float)
    private data class Target(var x: Float, var y: Float, val expires: Long = Long.MAX_VALUE)
    private data class Wave(val x: Float, val y: Float, val color: Int, val start: Long)

    private val preferences = context.getSharedPreferences("results", Context.MODE_PRIVATE)
    private var best = preferences.getInt("best", 0)
    private val commands = ConcurrentLinkedQueue<() -> Unit>()
    private var state = State.MENU
    private var level = Level.EASY
    private var endless = false
    private var dialog: AlertDialog? = null
    private var score = 0
    private var elapsed = 0L
    private var nextGold = 0L
    private var boardWidth = 0
    private var boardHeight = 0
    private var ballX = 100f
    private var ballY = 100f
    private var ballSpeedX = 0f
    private var ballSpeedY = 0f
    private val targets = mutableListOf<Target>()
    private val goldenTargets = mutableListOf<Target>()
    private val waves = mutableListOf<Wave>()

    private val density = resources.displayMetrics.density
    private val background = Paint()
    private val ballPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(-13f, -14f, 55f, Color.rgb(255, 158, 147),
            Color.rgb(220, 14, 45), Shader.TileMode.CLAMP)
    }
    private val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
        setShadowLayer(5f, 0f, 2f, Color.BLACK)
    }
    private val menuButton = RectF()
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    @Volatile private var tilt = Tilt(0f, 0f)
    private var sounds: SoundPool? = null
    private var hitSound = 0
    private var thread: Thread? = null
    @Volatile private var isRunning = false

    init {
        holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = Unit

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                stopGame()
                if (width <= 0 || height <= 0) return
                if (boardWidth > 0) {
                    val sx = width.toFloat() / boardWidth
                    val sy = height.toFloat() / boardHeight
                    ballX *= sx
                    ballY *= sy
                    for (target in targets + goldenTargets) {
                        target.x *= sx
                        target.y *= sy
                    }
                }
                boardWidth = width
                boardHeight = height
                background.shader = LinearGradient(0f, 0f, 0f, height.toFloat(),
                    Color.rgb(15, 33, 66), Color.BLACK, Shader.TileMode.CLAMP)
                text.textSize = minOf(17f * density, width / 22f)
                menuButton.set(width - 86f * density, 0f, width.toFloat(), 50f * density)
                startGame()
                if (state == State.MENU && dialog == null) showMenu()
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                stopGame()
            }
        })
    }

    override fun onDetachedFromWindow() {
        dialog?.dismiss()
        super.onDetachedFromWindow()
    }

    private fun showMenu() {
        if (!isAttachedToWindow || dialog != null) return
        val infinite = CheckBox(context).apply {
            text = "Бесконечная игра"
            isChecked = endless
            setPadding(12, 16, 12, 16)
        }
        val choices = Level.values().map { it.title + "  ·  " + it.count + " мишеней" }
        val menu = AlertDialog.Builder(context)
            .setTitle("Собери мишени")
            .setSingleChoiceItems(choices.toTypedArray(), level.ordinal, null)
            .setView(infinite)
            .setCancelable(false)
            .setPositiveButton("Играть") { window, _ ->
                val selected = Level.values()[(window as AlertDialog).listView.checkedItemPosition]
                val repeat = infinite.isChecked
                commands.add { newGame(selected, repeat) }
            }
            .setNeutralButton("Рекорды", null)
            .create()
        dialog = menu
        menu.setOnDismissListener { dialog = null }
        menu.show()
        menu.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val rows = results().mapIndexed { index, value -> "${index + 1}.    $value" }
            val records = AlertDialog.Builder(context)
                .setTitle("Пять лучших результатов")
                .setMessage(if (rows.isEmpty()) "Заверши первую игру" else rows.joinToString("\n"))
                .setPositiveButton("Назад", null)
                .show()
            menu.setOnDismissListener {
                records.dismiss()
                dialog = null
            }
        }
    }

    private fun results(): List<Int> =
        preferences.getString("top", "").orEmpty().split(',').mapNotNull { it.toIntOrNull() }

    private fun saveResult() {
        val top = (results() + score).sortedDescending().take(5)
        preferences.edit().putString("top", top.joinToString(",")).apply()
    }

    private fun newGame(selected: Level, repeat: Boolean) {
        level = selected
        endless = repeat
        score = 0
        elapsed = 0L
        nextGold = Random.nextLong(5000, 10001)
        ballX = minOf(100f, boardWidth / 2f)
        ballY = minOf(100f, boardHeight / 2f)
        ballSpeedX = 0f
        ballSpeedY = 0f
        waves.clear()
        targets.clear()
        goldenTargets.clear()
        spawnRound()
        state = State.PLAYING
    }

    private fun spawnRound() {
        repeat(level.count) { targets.add(randomTarget()) }
    }

    private fun randomTarget(expires: Long = Long.MAX_VALUE): Target {
        val margin = minOf(55f, boardWidth / 2f, boardHeight / 2f)
        val top = minOf(65f * density + margin, boardHeight / 2f)
        var candidate = Target(margin, top, expires)
        repeat(80) {
            val x = margin + Random.nextFloat() * (boardWidth - 2 * margin)
            val y = top + Random.nextFloat() * (boardHeight - top - margin)
            candidate = Target(x, y, expires)
            if (hypot(x - ballX, y - ballY) > BALL_RADIUS + TARGET_RADIUS + 15f &&
                (targets + goldenTargets).none { hypot(x - it.x, y - it.y) < 90f }
            ) return candidate
        }
        return candidate
    }

    private fun startGame() {
        accelerometer?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        sounds = SoundPool.Builder().setMaxStreams(5).setAudioAttributes(attributes).build().also {
            hitSound = it.load(context, R.raw.hit, 1)
        }
        isRunning = true
        thread = Thread(this, "MagicBall").also { it.start() }
    }

    private fun stopGame() {
        isRunning = false
        thread?.join()
        thread = null
        sensorManager.unregisterListener(this)
        tilt = Tilt(0f, 0f)
        sounds?.release()
        sounds = null
    }

    override fun run() {
        var previous = SystemClock.elapsedRealtime()
        while (isRunning) {
            val now = SystemClock.elapsedRealtime()
            while (true) {
                val command = commands.poll() ?: break
                command()
            }
            if (state == State.PLAYING || state == State.WON) {
                elapsed += now - previous
                waves.removeAll { elapsed - it.start >= 1000 }
                if (state == State.PLAYING) update()
            }
            previous = now
            draw()
            Thread.sleep(16)
        }
    }

    private fun update() {
        val acceleration = tilt
        ballSpeedX = (ballSpeedX + acceleration.x * level.sensitivity) * 0.98f
        ballSpeedY = (ballSpeedY + acceleration.y * level.sensitivity) * 0.98f
        // Ограничиваем шаг, чтобы шарик не пролетал сквозь мишени.
        val steps = (hypot(ballSpeedX, ballSpeedY) / 25f).toInt() + 1
        repeat(steps) {
            ballX += ballSpeedX / steps
            ballY += ballSpeedY / steps
            val edgeX = minOf(BALL_RADIUS, boardWidth / 2f)
            val edgeY = minOf(BALL_RADIUS, boardHeight / 2f)
            val boundedX = ballX.coerceIn(edgeX, boardWidth - edgeX)
            val boundedY = ballY.coerceIn(edgeY, boardHeight - edgeY)
            if (boundedX != ballX) ballSpeedX *= -0.5f
            if (boundedY != ballY) ballSpeedY *= -0.5f
            ballX = boundedX
            ballY = boundedY
            collect(targets, 1)
            collect(goldenTargets, 5)
        }
        if (targets.isEmpty()) {
            if (endless) spawnRound() else {
                state = State.WON
                goldenTargets.clear()
                saveResult()
                return
            }
        }
        if (elapsed >= nextGold) {
            goldenTargets.add(randomTarget(elapsed + Random.nextLong(5000, 10001)))
            nextGold = elapsed + Random.nextLong(5000, 10001)
        }
    }

    private fun collect(list: MutableList<Target>, points: Int) {
        val iterator = list.iterator()
        while (iterator.hasNext()) {
            val target = iterator.next()
            if (elapsed >= target.expires) {
                iterator.remove()
                continue
            }
            if (hypot(ballX - target.x, ballY - target.y) > BALL_RADIUS + TARGET_RADIUS) continue
            iterator.remove()
            score += points
            if (score > best) {
                best = score
                preferences.edit().putInt("best", best).apply()
            }
            ballSpeedX *= 1.07f
            ballSpeedY *= 1.07f
            waves.add(Wave(target.x, target.y, if (points == 1) Color.GREEN else GOLD, elapsed))
            sounds?.play(hitSound, 0.7f, 0.7f, 1, 0, if (points == 1) 1f else 1.4f)
        }
    }

    private fun draw() {
        val canvas = holder.lockCanvas() ?: return
        try {
            canvas.drawPaint(background)
            if (state == State.MENU) return
            for (target in targets) {
                targetPaint.color = Color.GREEN
                canvas.drawCircle(target.x, target.y, TARGET_RADIUS, targetPaint)
                ring.color = Color.rgb(10, 106, 75)
                canvas.drawCircle(target.x, target.y, 18f, ring)
                if (targets.size == 1) {
                    ring.color = Color.WHITE
                    val radius = 46f + 9f * sin(elapsed * 0.006).toFloat()
                    canvas.drawCircle(target.x, target.y, radius, ring)
                }
            }
            for (target in goldenTargets) {
                targetPaint.color = GOLD
                canvas.drawCircle(target.x, target.y, TARGET_RADIUS, targetPaint)
                targetPaint.color = Color.rgb(105, 61, 4)
                targetPaint.textAlign = Paint.Align.CENTER
                targetPaint.textSize = 42f
                canvas.drawText("★", target.x, target.y + 15f, targetPaint)
            }

            canvas.save()
            canvas.translate(ballX, ballY)
            canvas.drawCircle(0f, 0f, BALL_RADIUS, ballPaint)
            canvas.restore()
            for (wave in waves) {
                val progress = (elapsed - wave.start) / 1000f
                ring.color = wave.color
                ring.alpha = (255 * (1f - progress)).toInt()
                canvas.drawCircle(wave.x, wave.y, TARGET_RADIUS + 130f * progress, ring)
            }

            text.textAlign = Paint.Align.LEFT
            canvas.drawText("Счёт: $score", 12f * density, 23f * density, text)
            canvas.drawText("Рекорд: $best", 12f * density, 45f * density, text)
            text.textAlign = Paint.Align.CENTER
            canvas.drawText("Меню", menuButton.centerX(), 30f * density, text)
            if (state == State.PAUSED || state == State.WON) {
                canvas.drawColor(0x88000000.toInt())
                val won = state == State.WON
                val title = if (won) "ПОБЕДА! 🎉" else "ПАУЗА"
                val hint = if (won) "Коснись для новой игры" else "Коснись, чтобы продолжить"
                val centerX = boardWidth / 2f
                val centerY = boardHeight / 2f
                val normalSize = text.textSize
                text.textSize = normalSize * 1.65f
                canvas.drawText(title, centerX, centerY, text)
                text.textSize = normalSize
                canvas.drawText(hint, centerX, centerY + 36f * density, text)
                canvas.drawText("Меню", menuButton.centerX(), 30f * density, text)
            }
        } finally {
            holder.unlockCanvasAndPost(canvas)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_DOWN) return true
        val openMenu = menuButton.contains(event.x, event.y)
        commands.add {
            if (state == State.WON || openMenu && state != State.MENU) {
                if (state != State.WON && score > 0) saveResult()
                state = State.MENU
                post { showMenu() }
            } else if (state == State.PLAYING) {
                state = State.PAUSED
            } else if (state == State.PAUSED) {
                state = State.PLAYING
            }
        }
        return true
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type == Sensor.TYPE_ACCELEROMETER) {
            tilt = Tilt(-event.values[0], event.values[1])
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
