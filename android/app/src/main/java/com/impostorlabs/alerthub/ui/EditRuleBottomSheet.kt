package com.impostorlabs.alerthub.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.impostorlabs.alerthub.data.RoutingRule
import com.impostorlabs.alerthub.databinding.BottomSheetEditRuleBinding

class EditRuleBottomSheet : BottomSheetDialogFragment() {
    interface Listener {
        fun onRuleSaved(index: Int, rule: RoutingRule)
        fun onRuleDeleted(index: Int)
    }

    private var _binding: BottomSheetEditRuleBinding? = null
    private val binding get() = _binding!!

    private var ruleIndex: Int = -1
    private var initialRule: RoutingRule = defaultNewRule()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetEditRuleBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val tierAdapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_dropdown_item_1line,
            TIERS
        )
        binding.dropdownRuleTier.setAdapter(tierAdapter)

        binding.tvSheetTitle.text = if (ruleIndex >= 0) "Edit Rule: ${initialRule.id}" else "Add New Rule"
        binding.etRuleId.setText(initialRule.id)
        binding.etRuleDesc.setText(initialRule.description)
        binding.etRuleSources.setText(initialRule.sources.joinToString(", "))
        binding.etRulePattern.setText(initialRule.pattern)
        binding.dropdownRuleTier.setText(initialRule.tier, false)
        binding.etRuleChannel.setText(initialRule.channel)
        binding.etFlapHold.setText(initialRule.flapHoldSec.toString())
        binding.etAutoClearPoll.setText(initialRule.autoClearPollSec.toString())
        binding.etRecipients.setText(initialRule.recipients.joinToString(", "))
        binding.etStates.setText(initialRule.states.joinToString(", "))
        binding.etSeverities.setText(initialRule.severities.joinToString(", "))
        binding.switchRuleSheetEnabled.isChecked = initialRule.enabled

        binding.btnDeleteRule.visibility = if (ruleIndex >= 0) View.VISIBLE else View.GONE
        binding.btnDeleteRule.setOnClickListener {
            (activity as? Listener)?.onRuleDeleted(ruleIndex)
            dismiss()
        }

        binding.btnApplyRule.setOnClickListener {
            val id = binding.etRuleId.text?.toString()?.trim()?.lowercase().orEmpty()
            val sources = splitCsv(binding.etRuleSources.text?.toString().orEmpty())
            val tier = binding.dropdownRuleTier.text?.toString()?.trim().orEmpty()
            val channel = binding.etRuleChannel.text?.toString()?.trim()?.lowercase().orEmpty()
            if (id.isEmpty()) {
                Toast.makeText(requireContext(), "Rule ID is required", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (sources.isEmpty()) {
                Toast.makeText(requireContext(), "At least one source is required", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (channel.isEmpty()) {
                Toast.makeText(requireContext(), "Channel is required", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val updated = RoutingRule(
                id = id,
                description = binding.etRuleDesc.text?.toString()?.trim().orEmpty(),
                enabled = binding.switchRuleSheetEnabled.isChecked,
                sources = sources,
                pattern = binding.etRulePattern.text?.toString()?.trim().orEmpty(),
                states = splitCsv(binding.etStates.text?.toString().orEmpty()).map { it.lowercase() },
                severities = splitCsv(binding.etSeverities.text?.toString().orEmpty()).map { it.lowercase() },
                tier = if (tier in TIERS) tier else "active_warning",
                channel = channel,
                flapHoldSec = binding.etFlapHold.text?.toString()?.toIntOrNull()?.coerceIn(0, 86400) ?: 0,
                autoClearPollSec = binding.etAutoClearPoll.text?.toString()?.toIntOrNull()?.coerceIn(0, 86400) ?: 0,
                recipients = splitCsv(binding.etRecipients.text?.toString().orEmpty())
            )
            (activity as? Listener)?.onRuleSaved(ruleIndex, updated)
            dismiss()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "EditRuleBottomSheet"
        val TIERS = listOf(
            "urgent",
            "active_autoclear",
            "active_warning",
            "silent_tick",
            "email_todo_ping"
        )

        fun newInstance(index: Int, rule: RoutingRule?): EditRuleBottomSheet {
            return EditRuleBottomSheet().apply {
                this.ruleIndex = index
                this.initialRule = rule ?: defaultNewRule()
            }
        }

        private fun defaultNewRule() = RoutingRule(
            id = "custom-rule",
            description = "",
            enabled = true,
            sources = listOf("nagios"),
            tier = "active_warning",
            channel = "infra-warnings",
            recipients = listOf("primary_app")
        )

        private fun splitCsv(raw: String): List<String> {
            return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        }
    }
}
